from __future__ import annotations

import numpy as np
from fastapi.testclient import TestClient

from app.audio.codec import float32_to_int16, generate_test_tone, pcm_to_wav_bytes, wav_bytes_to_pcm
from app.audio.vad import DuplexVAD, EchoGuard
from app.config import VadConfig
from app.knowledge.db import KnowledgeDB
from app.knowledge.retriever import ForeignTradeRetriever
from app.knowledge.trainer import extract_correction_suggestions
from app.web.server import create_app


def test_knowledge_retrieval_and_tts_pronunciation(tmp_path):
    db = KnowledgeDB(tmp_path / "kb.db")
    retriever = ForeignTradeRetriever(db)

    # Seed data should correct "m o cute" -> MOQ and "eff oh bee" -> FOB
    res = retriever.build_translation_context(
        asr_raw="What is your m o cute and eff oh bee Shenzhen price?",
        profile_id=1,
        source_lang="en",
        target_lang="zh",
    )
    assert "MOQ" in res.asr_corrected
    assert "FOB" in res.asr_corrected
    assert len(res.applied_hotword_fixes) >= 2
    assert any(g["source_term"] == "MOQ" for g in res.matched_glossary)
    assert res.exact_memory_hit is not None
    assert "起订量" in res.exact_memory_hit["target_text"]

    # TTS pronunciation should expand acronyms cleanly
    spoken = retriever.apply_tts_pronunciation("Our FOB and CIF terms need B/L copy.", profile_id=1, target_lang="en")
    assert "F O B" in spoken
    assert "C I F" in spoken
    assert "bill of lading" in spoken


def test_profile_inheritance_and_override(tmp_path):
    db = KnowledgeDB(tmp_path / "kb.db")
    retriever = ForeignTradeRetriever(db)

    prof = db.create_profile("LED 照明客户 A", "LED", "专有行话")
    db.add_glossary(
        profile_id=prof["id"],
        source_lang="zh",
        target_lang="en",
        source_term="光衰",
        target_term="lumen depreciation",
        category="LED技术",
    )
    # Profile inherits global "开模费" and adds profile-specific "光衰"
    matched = retriever.match_glossary("开模费和光衰测试报告", profile_id=prof["id"], source_lang="zh", target_lang="en")
    terms = {m["source_term"]: m["target_term"] for m in matched}
    assert terms["开模费"] == "tooling cost"
    assert terms["光衰"] == "lumen depreciation"


def test_extract_correction_suggestions():
    sugs = extract_correction_suggestions(
        "Please quote eff oh bee price for 304 stainless still",
        "Please quote FOB price for 304 stainless steel",
    )
    pairs = {(s["wrong_phrase"].lower(), s["correct_term"]) for s in sugs}
    assert ("eff oh bee", "FOB") in pairs
    assert ("still", "steel") in pairs


def test_vad_ducking_and_echo_guard():
    cfg = VadConfig(energy_threshold=0.02, ducking_multiplier=3.0, silence_ms=160, min_speech_ms=120, pre_roll_ms=40)
    vad = DuplexVAD(cfg, sample_rate=16000, frame_ms=20)
    frame_samples = 320
    t = np.arange(frame_samples, dtype=np.float32) / 16000.0
    # 1kHz speech-like tone at moderate amplitude (passes 0.02, blocked when ducked to 0.06)
    crosstalk = (np.sin(2 * np.pi * 1000 * t) * 0.035).astype(np.float32)
    loud_voice = (np.sin(2 * np.pi * 1000 * t) * 0.18).astype(np.float32)
    silence = np.zeros(frame_samples, dtype=np.float32)

    # Crosstalk while peer is playing must NOT trigger speech
    for _ in range(10):
        assert vad.process_frame(crosstalk, peer_is_playing=True) is None

    # Genuine voice utterance followed by silence should emit a complete SpeechSegment
    seg = None
    for _ in range(8):
        assert vad.process_frame(loud_voice, peer_is_playing=False) is None
    for _ in range(10):
        seg = vad.process_frame(silence, peer_is_playing=False)
        if seg is not None:
            break
    assert seg is not None
    assert seg.pcm_int16.size > 0

    # EchoGuard should suppress near-identical text within the window
    guard = EchoGuard(window_sec=5.0, similarity_threshold=0.8)
    guard.record_played("card1", "Our standard payment term is 30% T/T deposit.")
    assert guard.is_echo("card1", "Our standard payment term is 30% T/T deposit") is True
    assert guard.is_echo("card1", "Can we ship by air next Friday?") is False


def test_wav_roundtrip():
    tone = generate_test_tone(freq=880.0, duration=0.25, sample_rate=16000, amplitude=0.3)
    pcm = float32_to_int16(tone)
    wav_data = pcm_to_wav_bytes(pcm, sample_rate=16000)
    pcm2, rate = wav_bytes_to_pcm(wav_data, target_rate=16000)
    assert rate == 16000
    assert abs(pcm2.size - pcm.size) <= 2


def test_api_end_to_end_training_and_simulation(tmp_path):
    app = create_app(
        db_path=tmp_path / "test_kb.db",
        config_path=tmp_path / "test_cfg.yaml",
        clips_dir=tmp_path / "clips",
    )
    with TestClient(app) as client:
        # 1. Index page & audio device enumeration
        assert client.get("/").status_code == 200
        devs = client.get("/api/audio/devices").json()
        assert "inputs" in devs and "outputs" in devs

        # 2. Upload daily voice WAV -> auto ASR + pre-translation
        tone_pcm = float32_to_int16(generate_test_tone(freq=660.0, duration=0.4, sample_rate=16000))
        wav_bytes = pcm_to_wav_bytes(tone_pcm, sample_rate=16000)
        ana = client.post(
            "/api/train/analyze-audio",
            files={"file": ("client_voice.wav", wav_bytes, "audio/wav")},
            data={"source_lang": "en", "target_lang": "zh", "profile_id": "1"},
        )
        assert ana.status_code == 200
        ana_json = ana.json()
        assert ana_json["audio_path"].endswith(".wav")
        assert client.get(f"/api/clips/{ana_json['audio_path']}").status_code == 200

        # 3. Save explicit ground-truth answer + new hotword + new glossary term
        save_resp = client.post(
            "/api/train/save",
            json={
                "profile_id": 1,
                "source_lang": "en",
                "target_lang": "zh",
                "asr_raw": "We need two hundred cartons of X H three zero four urgently",
                "source_text": "We need 200 cartons of XH-304 urgently",
                "target_text": "我们急需 200 箱 XH-304 型号产品。",
                "audio_path": ana_json["audio_path"],
                "tags": "加急单,XH-304",
                "hotwords_to_add": [{"wrong_phrase": "X H three zero four", "correct_term": "XH-304"}],
                "glossary_to_add": [{"source_term": "cartons", "target_term": "箱"}],
            },
        )
        assert save_resp.status_code == 200
        assert len(save_resp.json()["added_hotwords"]) == 1
        assert len(save_resp.json()["added_glossary"]) == 1

        # 4. Simulate an incoming call with the noisy ASR phrase -> should immediately hit the learned answer!
        sim = client.post(
            "/api/bridge/simulate",
            json={
                "channel_id": "A_to_B",
                "text": "We need two hundred cartons of X H three zero four urgently",
                "play_to_card": False,
            },
        )
        assert sim.status_code == 200
        res = sim.json()["result"]
        assert "XH-304" in res["log"]["asr_corrected"]
        assert res["log"]["translated_text"] == "我们急需 200 箱 XH-304 型号产品。"

        # 5. Flag the call log and verify it appears in flagged review list
        log_id = res["log"]["id"]
        flag = client.post(f"/api/call-logs/{log_id}/flag", json={"flagged": True})
        assert flag.status_code == 200 and flag.json()["flagged"] is True
        flagged_list = client.get("/api/call-logs?flagged_only=true").json()
        assert any(item["id"] == log_id for item in flagged_list)

        # 6. Run regression evaluation over all saved ground-truth answers
        reg = client.post("/api/train/regression", json={"profile_id": 1})
        assert reg.status_code == 200
        reg_json = reg.json()
        assert reg_json["total"] >= 5
        assert reg_json["passed"] == reg_json["total"]

        # 7. CSV export & import
        csv_resp = client.get("/api/kb/glossary/export?profile_id=1")
        assert csv_resp.status_code == 200
        assert "tooling cost" in csv_resp.text

        # 8. Engine connectivity test endpoint (demo engines) & timings field
        assert "timings" in res and "first_audio_ms" in res["timings"]
        test_eng = client.post("/api/engines/test", json={"target": "all"})
        assert test_eng.status_code == 200
        tj = test_eng.json()
        assert tj["asr"]["ok"] is True
        assert tj["llm"]["ok"] is True
        assert tj["tts"]["ok"] is True
        assert tj["tts"]["audio_url"].startswith("/api/clips/")


def test_env_secret_resolution_and_factory(tmp_path):
    from app.config import EnginesConfig, resolve_engine_secrets
    from app.engines.edge_tts_engine import EdgeTTSEngine
    from app.engines.factory import build_engines
    from app.engines.providers import DashScopeASR, DeepSeekTranslator, SiliconFlowASR

    env_file = tmp_path / ".env"
    env_file.write_text(
        'SILICONFLOW_API_KEY="sf-secret-123"\n'
        "DASHSCOPE_API_KEY=ds-bailian-456\n"
        "DEEPSEEK_API_KEY=dsk-789\n",
        encoding="utf-8",
    )

    cfg_sf = EnginesConfig(asr_provider="siliconflow", llm_provider="deepseek", tts_provider="edge_tts")
    sec_sf = resolve_engine_secrets(cfg_sf, env_path=env_file)
    assert sec_sf["asr_key"] == "sf-secret-123" and sec_sf["asr_source"] == "env:SILICONFLOW_API_KEY"
    assert sec_sf["llm_key"] == "dsk-789" and sec_sf["llm_source"] == "env:DEEPSEEK_API_KEY"
    assert sec_sf["tts_source"] == "not_required"

    cfg_ds = EnginesConfig(asr_provider="dashscope", llm_provider="deepseek", tts_provider="edge_tts")
    sec_ds = resolve_engine_secrets(cfg_ds, env_path=env_file)
    assert sec_ds["asr_key"] == "ds-bailian-456" and sec_ds["asr_source"] == "env:DASHSCOPE_API_KEY"

    # Explicit config key takes precedence over .env
    cfg_override = EnginesConfig(
        asr_provider="siliconflow",
        asr_api_key="ui-explicit-key",
        llm_provider="deepseek",
        tts_provider="edge_tts",
    )
    sec_ov = resolve_engine_secrets(cfg_override, env_path=env_file)
    assert sec_ov["asr_key"] == "ui-explicit-key" and sec_ov["asr_source"] == "config"

    asr, llm, tts = build_engines(cfg_sf)
    assert isinstance(asr, SiliconFlowASR)
    assert isinstance(llm, DeepSeekTranslator)
    assert isinstance(tts, EdgeTTSEngine)

    asr2, _, _ = build_engines(cfg_ds)
    assert isinstance(asr2, DashScopeASR)


def test_provider_adapters_with_mock_http():
    import asyncio
    import json
    import httpx

    from app.engines.providers import DashScopeASR, DeepSeekTranslator, SiliconFlowASR
    from app.knowledge.retriever import RetrievalResult

    pcm = float32_to_int16(generate_test_tone(freq=440.0, duration=0.2, sample_rate=16000))

    async def _run():
        # 1. SiliconFlowASR strips SenseVoice tags
        def sf_handler(request: httpx.Request) -> httpx.Response:
            assert request.url.path.endswith("/audio/transcriptions")
            assert request.headers["Authorization"] == "Bearer sf-key"
            return httpx.Response(200, json={"text": "<|en|><|NEUTRAL|><|Speech|>Our FOB price is twelve dollars."})

        sf = SiliconFlowASR(api_key="sf-key")
        sf._client = httpx.AsyncClient(transport=httpx.MockTransport(sf_handler))
        try:
            text = await sf.transcribe(pcm, sample_rate=16000, language="en", hotword_prompt="FOB, MOQ")
            assert text == "Our FOB price is twelve dollars."
        finally:
            await sf.aclose()

        # 2. DashScopeASR sends base64 input_audio + hotword prompt
        captured = {}

        def ds_handler(request: httpx.Request) -> httpx.Response:
            assert request.url.path.endswith("/chat/completions")
            body = json.loads(request.content.decode("utf-8"))
            captured["body"] = body
            return httpx.Response(
                200,
                json={"choices": [{"message": {"content": "What is your MOQ and tooling cost?"}}]},
            )

        ds = DashScopeASR(api_key="ds-key")
        ds._client = httpx.AsyncClient(transport=httpx.MockTransport(ds_handler))
        try:
            text = await ds.transcribe(pcm, sample_rate=16000, language="en", hotword_prompt="MOQ, tooling cost")
            assert text == "What is your MOQ and tooling cost?"
            msgs = captured["body"]["messages"]
            assert msgs[0]["role"] == "system" and "MOQ" in msgs[0]["content"]
            assert msgs[1]["content"][0]["type"] == "input_audio"
            assert msgs[1]["content"][0]["input_audio"]["data"].startswith("data:audio/wav;base64,")
        finally:
            await ds.aclose()

        # 3. DeepSeekTranslator streams SSE tokens and yields clause-by-clause
        sse_chunks = [
            'data: {"choices":[{"delta":{"content":"The tooling cost is "}}]}\n\n',
            'data: {"choices":[{"delta":{"content":"$2,000. "}}]}\n\n',
            'data: {"choices":[{"delta":{"content":"Lead time is 15 days."}}]}\n\n',
            "data: [DONE]\n\n",
        ]

        def deepseek_handler(request: httpx.Request) -> httpx.Response:
            assert request.url.path.endswith("/chat/completions")
            body = json.loads(request.content.decode("utf-8"))
            assert body["stream"] is True
            assert body["model"] == "deepseek-flash"
            assert body["thinking"] == {"type": "disabled"}
            return httpx.Response(
                200,
                headers={"content-type": "text/event-stream"},
                content="".join(sse_chunks).encode("utf-8"),
            )

        llm = DeepSeekTranslator(api_key="dsk-key")
        llm._client = httpx.AsyncClient(transport=httpx.MockTransport(deepseek_handler))
        try:
            retrieval = RetrievalResult(
                asr_raw="开模费2000美金，交期15天。",
                asr_corrected="开模费2000美金，交期15天。",
            )
            clauses = []
            async for clause in llm.translate_clauses(
                text="开模费2000美金，交期15天。",
                source_lang="zh",
                target_lang="en",
                retrieval=retrieval,
                history=[],
            ):
                clauses.append(clause)
            assert clauses == ["The tooling cost is $2,000.", "Lead time is 15 days."]
        finally:
            await llm.aclose()

    asyncio.run(_run())

