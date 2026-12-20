from __future__ import annotations

import asyncio
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Optional

from fastapi import FastAPI, File, Form, HTTPException, Query, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, PlainTextResponse
from pydantic import BaseModel, Field

from app.audio.codec import decode_audio_bytes, float32_to_int16, generate_test_tone, save_wav_clip
from app.audio.devices import list_audio_devices, play_test_tone
from app.config import (
    CLIPS_DIR,
    CONFIG_PATH,
    DB_PATH,
    AppConfig,
    EnginesConfig,
    ensure_directories,
    load_config,
    resolve_engine_secrets,
)
from app.core.bridge import DuplexBridge
from app.engines.factory import build_engines
from app.knowledge.db import KnowledgeDB
from app.knowledge.retriever import ForeignTradeRetriever
from app.knowledge.trainer import ForeignTradeTrainer, extract_correction_suggestions


STATIC_DIR = Path(__file__).resolve().parent / "static"


class StartBridgeReq(BaseModel):
    mode: str = "translating"


class MuteReq(BaseModel):
    channel_id: str
    muted: bool


class SimulateReq(BaseModel):
    channel_id: str = "A_to_B"
    text: str
    play_to_card: bool = False


class TestToneReq(BaseModel):
    device_id: int
    freq: float = 880.0
    gain: float = 0.25


class FlagReq(BaseModel):
    flagged: bool


class ProfileCreateReq(BaseModel):
    name: str
    industry: str = ""
    description: str = ""


class HotwordCreateReq(BaseModel):
    profile_id: int = 1
    lang: str = "en"
    wrong_phrase: str = ""
    correct_term: str
    weight: float = 1.5
    notes: str = ""


class GlossaryCreateReq(BaseModel):
    profile_id: int = 1
    source_lang: str = "zh"
    target_lang: str = "en"
    source_term: str
    target_term: str
    category: str = "通用外贸"
    notes: str = ""


class MemoryCreateReq(BaseModel):
    profile_id: int = 1
    source_lang: str = "en"
    target_lang: str = "zh"
    asr_raw: str = ""
    source_text: str
    target_text: str
    audio_path: str = ""
    tags: str = ""
    notes: str = ""
    source_type: str = "daily"


class TTSRuleCreateReq(BaseModel):
    profile_id: int = 1
    lang: str = "en"
    term: str
    spoken_form: str
    notes: str = ""


class SuggestHotwordsReq(BaseModel):
    asr_raw: str
    source_text: str


class SaveAnnotatedReq(BaseModel):
    profile_id: int = 1
    source_lang: str = "en"
    target_lang: str = "zh"
    asr_raw: str = ""
    source_text: str
    target_text: str
    audio_path: str = ""
    tags: str = ""
    notes: str = ""
    source_type: str = "daily"
    hotwords_to_add: list[dict[str, str]] = Field(default_factory=list)
    glossary_to_add: list[dict[str, str]] = Field(default_factory=list)
    call_log_id: Optional[int] = None


class RegressionReq(BaseModel):
    profile_id: int = 1


class CsvImportReq(BaseModel):
    profile_id: int = 1
    csv_text: str


class EngineTestReq(BaseModel):
    target: str = "all"  # all | asr | llm | tts
    engines: Optional[EnginesConfig] = None
    sample_text: str = "你好，请问这套五金件的开模费和FOB深圳报价是多少？"
    sample_lang: str = "zh"
    target_lang: str = "en"


def create_app(
    *,
    db_path: Path = DB_PATH,
    config_path: Path = CONFIG_PATH,
    clips_dir: Path = CLIPS_DIR,
) -> FastAPI:
    ensure_directories()
    clips_dir.mkdir(parents=True, exist_ok=True)
    cfg = load_config(config_path)
    db = KnowledgeDB(db_path)
    retriever = ForeignTradeRetriever(db)
    trainer = ForeignTradeTrainer(db, retriever)
    bridge = DuplexBridge(cfg=cfg, db=db, retriever=retriever)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        yield
        await bridge.aclose()

    app = FastAPI(title="WhatsApp 外贸双工实时翻译台", lifespan=lifespan)
    app.state.bridge = bridge
    app.state.db = db
    app.state.retriever = retriever
    app.state.trainer = trainer
    app.state.config_path = config_path
    app.state.clips_dir = clips_dir

    # ---------- UI & Clips ----------
    @app.get("/", response_class=HTMLResponse)
    async def index() -> HTMLResponse:
        html_path = STATIC_DIR / "index.html"
        return HTMLResponse(html_path.read_text(encoding="utf-8"))

    @app.get("/api/clips/{filename}")
    async def get_clip(filename: str) -> FileResponse:
        safe_name = Path(filename).name
        if safe_name != filename or not safe_name.endswith(".wav"):
            raise HTTPException(status_code=400, detail="非法音频文件名")
        file_path = clips_dir / safe_name
        if not file_path.exists():
            raise HTTPException(status_code=404, detail="音频文件不存在")
        return FileResponse(str(file_path), media_type="audio/wav", filename=safe_name)

    # ---------- Config & Status ----------
    @app.get("/api/config")
    async def get_config() -> dict[str, Any]:
        return bridge.cfg.model_dump(mode="python")

    @app.put("/api/config")
    async def update_config(payload: AppConfig) -> dict[str, Any]:
        was_mode = bridge.mode
        bridge.apply_config(payload, persist=True)
        # Keep config saved to custom config_path during tests
        if config_path != CONFIG_PATH:
            from app.config import save_config
            save_config(payload, config_path)
        if was_mode != "stopped":
            # Keep running mode synced on gain/VAD/engine changes
            await bridge.broadcast({"type": "status", "status": bridge.status()})
        return {"ok": True, "config": bridge.cfg.model_dump(mode="python"), "status": bridge.status()}

    @app.get("/api/status")
    async def get_status() -> dict[str, Any]:
        return bridge.status()

    @app.post("/api/engines/test")
    async def api_test_engines(req: EngineTestReq) -> dict[str, Any]:
        eng_cfg = req.engines or bridge.cfg.engines
        secrets = resolve_engine_secrets(eng_cfg)
        asr_eng, llm_eng, tts_eng = build_engines(eng_cfg)
        report: dict[str, Any] = {"secrets": {
            "asr_source": secrets["asr_source"],
            "llm_source": secrets["llm_source"],
            "tts_source": secrets["tts_source"],
        }}
        profile_id = bridge.cfg.channels.active_profile_id
        sample_rate = bridge.cfg.audio.sample_rate
        tts_pcm = None

        try:
            # Test TTS first so its generated speech audio can also feed ASR testing!
            if req.target in ("all", "tts", "asr"):
                t0 = time.perf_counter()
                try:
                    tts_text = (
                        "Hello, what is your FOB Shenzhen price and MOQ?"
                        if req.target == "asr"
                        else req.sample_text
                    )
                    tts_lang = "en" if req.target == "asr" else req.sample_lang
                    spoken = retriever.apply_tts_pronunciation(tts_text, profile_id=profile_id, target_lang=tts_lang)
                    pcm, rate = await tts_eng.synthesize(spoken, language=tts_lang, target_rate=sample_rate)
                    tts_pcm = (pcm, rate)
                    if req.target in ("all", "tts"):
                        clip_name = save_wav_clip(pcm, directory=clips_dir, prefix="test_tts", sample_rate=rate)
                        report["tts"] = {
                            "ok": True,
                            "provider": eng_cfg.tts_provider,
                            "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                            "duration_sec": round(pcm.size / max(rate, 1), 2),
                            "spoken_text": spoken,
                            "audio_url": f"/api/clips/{clip_name}",
                        }
                except Exception as exc:
                    if req.target in ("all", "tts"):
                        report["tts"] = {
                            "ok": False,
                            "provider": eng_cfg.tts_provider,
                            "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                            "error": str(exc),
                        }

            if req.target in ("all", "asr"):
                t0 = time.perf_counter()
                try:
                    if tts_pcm is not None and tts_pcm[0].size > 0 and eng_cfg.tts_provider != "demo":
                        pcm, rate = tts_pcm
                    else:
                        pcm = float32_to_int16(generate_test_tone(freq=660.0, duration=0.8, sample_rate=sample_rate))
                        rate = sample_rate
                    asr_lang = "en" if req.target == "asr" else req.sample_lang
                    hotword = retriever.get_asr_prompt(profile_id=profile_id, source_lang=asr_lang)
                    text = await asr_eng.transcribe(pcm, sample_rate=rate, language=asr_lang, hotword_prompt=hotword)
                    report["asr"] = {
                        "ok": True,
                        "provider": eng_cfg.asr_provider,
                        "model": eng_cfg.asr_model,
                        "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                        "text": text,
                    }
                except Exception as exc:
                    report["asr"] = {
                        "ok": False,
                        "provider": eng_cfg.asr_provider,
                        "model": eng_cfg.asr_model,
                        "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                        "error": str(exc),
                    }

            if req.target in ("all", "llm"):
                t0 = time.perf_counter()
                try:
                    ctx = retriever.build_translation_context(
                        asr_raw=req.sample_text,
                        profile_id=profile_id,
                        source_lang=req.sample_lang,
                        target_lang=req.target_lang,
                    )
                    # Force calling the actual LLM during connectivity test (bypass exact_memory_hit shortcut)
                    ctx.exact_memory_hit = None
                    out = await llm_eng.translate(
                        text=ctx.asr_corrected,
                        source_lang=req.sample_lang,
                        target_lang=req.target_lang,
                        retrieval=ctx,
                        history=[],
                    )
                    report["llm"] = {
                        "ok": True,
                        "provider": eng_cfg.llm_provider,
                        "model": eng_cfg.llm_model,
                        "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                        "source": ctx.asr_corrected,
                        "translated": out,
                        "matched_terms": [g["source_term"] for g in ctx.matched_glossary],
                    }
                except Exception as exc:
                    report["llm"] = {
                        "ok": False,
                        "provider": eng_cfg.llm_provider,
                        "model": eng_cfg.llm_model,
                        "latency_ms": int(round((time.perf_counter() - t0) * 1000)),
                        "error": str(exc),
                    }
        finally:
            await asr_eng.aclose()
            await llm_eng.aclose()
            await tts_eng.aclose()

        return report

    # ---------- Audio Devices & Hardware Calibration ----------
    @app.get("/api/audio/devices")
    async def get_audio_devices(show_all: bool = Query(default=False)) -> dict[str, Any]:
        return list_audio_devices(preferred_host_api=bridge.cfg.audio.host_api, show_all=show_all)

    @app.post("/api/audio/test-tone")
    async def api_test_tone(req: TestToneReq) -> dict[str, Any]:
        try:
            result = await asyncio.to_thread(play_test_tone, req.device_id, req.freq, 0.65, req.gain)
            return {"ok": True, **result}
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    # ---------- Duplex Bridge Control ----------
    @app.post("/api/bridge/start")
    async def api_start_bridge(req: StartBridgeReq) -> dict[str, Any]:
        try:
            state = await bridge.start(mode=req.mode)
            return {"ok": True, "status": state}
        except Exception as exc:
            raise HTTPException(status_code=400, detail=f"启动双声卡失败: {exc}") from exc

    @app.post("/api/bridge/stop")
    async def api_stop_bridge() -> dict[str, Any]:
        state = await bridge.stop()
        return {"ok": True, "status": state}

    @app.post("/api/bridge/clear-queues")
    async def api_clear_queues() -> dict[str, Any]:
        bridge.clear_queues()
        return {"ok": True}

    @app.post("/api/bridge/clear-history")
    async def api_clear_history() -> dict[str, Any]:
        bridge.clear_history()
        return {"ok": True}

    @app.post("/api/bridge/mute")
    async def api_mute(req: MuteReq) -> dict[str, Any]:
        try:
            bridge.set_mute(req.channel_id, req.muted)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        state = bridge.status()
        await bridge.broadcast({"type": "status", "status": state})
        return {"ok": True, "status": state}

    @app.post("/api/bridge/simulate")
    async def api_simulate(req: SimulateReq) -> dict[str, Any]:
        ch = bridge.channel_a_to_b if req.channel_id == "A_to_B" else bridge.channel_b_to_a
        result = await ch.simulate_text_utterance(req.text, play_to_card=req.play_to_card)
        if result is None:
            return {"ok": True, "suppressed_or_empty": True}
        return {"ok": True, "result": result}

    # ---------- Call Logs & One-Click Flagging ----------
    @app.get("/api/call-logs")
    async def api_call_logs(flagged_only: bool = False, limit: int = 100) -> list[dict[str, Any]]:
        return db.list_call_logs(flagged_only=flagged_only, limit=limit)

    @app.post("/api/call-logs/{log_id}/flag")
    async def api_flag_log(log_id: int, req: FlagReq) -> dict[str, Any]:
        updated = db.set_call_log_flag(log_id, req.flagged)
        if not updated:
            raise HTTPException(status_code=404, detail="通话记录不存在")
        return updated

    # ---------- Daily Voice Recording & Ground-Truth Annotation ----------
    @app.post("/api/train/analyze-audio")
    async def api_analyze_audio(
        file: UploadFile = File(...),
        source_lang: str = Form(default="en"),
        target_lang: str = Form(default="zh"),
        profile_id: int = Form(default=1),
    ) -> dict[str, Any]:
        raw_bytes = await file.read()
        if not raw_bytes:
            raise HTTPException(status_code=400, detail="上传音频为空")
        try:
            pcm, rate = await asyncio.to_thread(
                decode_audio_bytes,
                raw_bytes,
                file.filename or "recording.wav",
                bridge.cfg.audio.sample_rate,
            )
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        clip_name = save_wav_clip(pcm, directory=clips_dir, prefix="daily", sample_rate=rate)
        asr_engine, translator_engine, _ = bridge.get_engines()
        hotword_prompt = retriever.get_asr_prompt(profile_id=profile_id, source_lang=source_lang)
        asr_raw = await asr_engine.transcribe(
            pcm_int16=pcm,
            sample_rate=rate,
            language=source_lang,
            hotword_prompt=hotword_prompt,
        )
        retrieval = retriever.build_translation_context(
            asr_raw=asr_raw,
            profile_id=profile_id,
            source_lang=source_lang,
            target_lang=target_lang,
        )
        predicted = await translator_engine.translate(
            text=retrieval.asr_corrected,
            source_lang=source_lang,
            target_lang=target_lang,
            retrieval=retrieval,
            history=[],
        )
        return {
            "audio_path": clip_name,
            "duration_sec": round(pcm.size / max(rate, 1), 2),
            "asr_raw": asr_raw,
            "asr_corrected": retrieval.asr_corrected,
            "applied_hotword_fixes": retrieval.applied_hotword_fixes,
            "predicted_translation": predicted,
            "matched_glossary": retrieval.matched_glossary,
            "similar_examples": retrieval.similar_examples,
            "exact_memory_hit": retrieval.exact_memory_hit is not None,
        }

    @app.post("/api/train/suggest-hotwords")
    async def api_suggest_hotwords(req: SuggestHotwordsReq) -> dict[str, Any]:
        return {"suggestions": extract_correction_suggestions(req.asr_raw, req.source_text)}

    @app.post("/api/train/save")
    async def api_save_annotated(req: SaveAnnotatedReq) -> dict[str, Any]:
        if not req.source_text.strip() or not req.target_text.strip():
            raise HTTPException(status_code=400, detail="原文和标准翻译答案均不能为空")
        return trainer.save_annotated_sample(
            profile_id=req.profile_id,
            source_lang=req.source_lang,
            target_lang=req.target_lang,
            asr_raw=req.asr_raw,
            source_text=req.source_text,
            target_text=req.target_text,
            audio_path=req.audio_path,
            tags=req.tags,
            notes=req.notes,
            source_type=req.source_type,
            hotwords_to_add=req.hotwords_to_add,
            glossary_to_add=req.glossary_to_add,
            call_log_id=req.call_log_id,
        )

    @app.post("/api/train/regression")
    async def api_regression(req: RegressionReq) -> dict[str, Any]:
        _, translator_engine, _ = bridge.get_engines()
        return await trainer.run_regression_eval(translator_engine, profile_id=req.profile_id)

    # ---------- Knowledge Base CRUD ----------
    @app.get("/api/kb/stats")
    async def api_kb_stats(profile_id: int = 1) -> dict[str, int]:
        return db.get_stats(profile_id=profile_id)

    @app.get("/api/kb/profiles")
    async def api_list_profiles() -> list[dict[str, Any]]:
        return db.list_profiles()

    @app.post("/api/kb/profiles")
    async def api_create_profile(req: ProfileCreateReq) -> dict[str, Any]:
        try:
            return db.create_profile(req.name, req.industry, req.description)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=f"创建档案失败: {exc}") from exc

    @app.delete("/api/kb/profiles/{profile_id}")
    async def api_delete_profile(profile_id: int) -> dict[str, Any]:
        try:
            ok = db.delete_profile(profile_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        if not ok:
            raise HTTPException(status_code=404, detail="档案不存在")
        return {"ok": True}

    @app.get("/api/kb/hotwords")
    async def api_list_hotwords(profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        return db.list_hotwords(profile_id=profile_id, include_global=include_global)

    @app.post("/api/kb/hotwords")
    async def api_add_hotword(req: HotwordCreateReq) -> dict[str, Any]:
        return db.add_hotword(
            correct_term=req.correct_term,
            lang=req.lang,
            wrong_phrase=req.wrong_phrase,
            weight=req.weight,
            notes=req.notes,
            profile_id=req.profile_id,
        )

    @app.delete("/api/kb/hotwords/{item_id}")
    async def api_del_hotword(item_id: int) -> dict[str, Any]:
        return {"ok": db.delete_hotword(item_id)}

    @app.get("/api/kb/glossary")
    async def api_list_glossary(profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        return db.list_glossary(profile_id=profile_id, include_global=include_global)

    @app.post("/api/kb/glossary")
    async def api_add_glossary(req: GlossaryCreateReq) -> dict[str, Any]:
        return db.add_glossary(
            source_term=req.source_term,
            target_term=req.target_term,
            source_lang=req.source_lang,
            target_lang=req.target_lang,
            category=req.category,
            notes=req.notes,
            profile_id=req.profile_id,
        )

    @app.delete("/api/kb/glossary/{item_id}")
    async def api_del_glossary(item_id: int) -> dict[str, Any]:
        return {"ok": db.delete_glossary(item_id)}

    @app.get("/api/kb/glossary/export", response_class=PlainTextResponse)
    async def api_export_glossary(profile_id: Optional[int] = None) -> PlainTextResponse:
        csv_text = db.export_glossary_csv(profile_id=profile_id)
        return PlainTextResponse(
            content="\ufeff" + csv_text,
            media_type="text/csv; charset=utf-8",
            headers={"Content-Disposition": 'attachment; filename="foreign_trade_glossary.csv"'},
        )

    @app.post("/api/kb/glossary/import")
    async def api_import_glossary(req: CsvImportReq) -> dict[str, Any]:
        count = db.import_glossary_csv(req.csv_text, profile_id=req.profile_id)
        return {"ok": True, "imported": count}

    @app.get("/api/kb/memory")
    async def api_list_memory(profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        return db.list_memory(profile_id=profile_id, include_global=include_global)

    @app.post("/api/kb/memory")
    async def api_add_memory(req: MemoryCreateReq) -> dict[str, Any]:
        return db.add_memory(
            source_text=req.source_text,
            target_text=req.target_text,
            source_lang=req.source_lang,
            target_lang=req.target_lang,
            asr_raw=req.asr_raw,
            audio_path=req.audio_path,
            tags=req.tags,
            notes=req.notes,
            source_type=req.source_type,
            profile_id=req.profile_id,
        )

    @app.delete("/api/kb/memory/{item_id}")
    async def api_del_memory(item_id: int) -> dict[str, Any]:
        return {"ok": db.delete_memory(item_id)}

    @app.get("/api/kb/tts")
    async def api_list_tts(profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        return db.list_tts_rules(profile_id=profile_id, include_global=include_global)

    @app.post("/api/kb/tts")
    async def api_add_tts(req: TTSRuleCreateReq) -> dict[str, Any]:
        return db.add_tts_rule(
            term=req.term,
            spoken_form=req.spoken_form,
            lang=req.lang,
            notes=req.notes,
            profile_id=req.profile_id,
        )

    @app.delete("/api/kb/tts/{item_id}")
    async def api_del_tts(item_id: int) -> dict[str, Any]:
        return {"ok": db.delete_tts_rule(item_id)}

    # ---------- Real-Time WebSocket ----------
    @app.websocket("/ws")
    async def websocket_endpoint(ws: WebSocket) -> None:
        await ws.accept()
        q = bridge.subscribe()
        try:
            await ws.send_json({"type": "status", "status": bridge.status()})
            while True:
                event = await q.get()
                await ws.send_json(event)
        except WebSocketDisconnect:
            pass
        except Exception:
            pass
        finally:
            bridge.unsubscribe(q)

    return app


app = create_app()
