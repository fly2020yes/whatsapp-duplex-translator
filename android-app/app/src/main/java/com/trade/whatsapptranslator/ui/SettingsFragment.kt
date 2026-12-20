package com.trade.whatsapptranslator.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.trade.whatsapptranslator.core.DuplexCallController
import com.trade.whatsapptranslator.core.DuplexMode
import com.trade.whatsapptranslator.core.EngineSettings
import com.trade.whatsapptranslator.databinding.FragmentSettingsBinding
import com.trade.whatsapptranslator.engines.LocalSenseVoiceHolder
import com.trade.whatsapptranslator.engines.LocalSenseVoiceModelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val controller: DuplexCallController
        get() = (requireActivity() as MainActivity).controller

    private val asrProviders = listOf("local_sensevoice", "siliconflow", "dashscope", "openai_compat", "demo")
    private val asrLabels = listOf(
        "端侧离线 SenseVoiceSmall（强烈推荐 · 永久免费 <150ms）",
        "硅基流动 SenseVoiceSmall（云端 · 需余额）",
        "阿里百炼 Qwen3-ASR-Flash（支持热词引导）",
        "OpenAI / Groq 兼容接口",
        "离线本地演示（不联网）",
    )

    private val llmProviders = listOf("deepseek", "openai_compat", "demo")
    private val llmLabels = listOf(
        "DeepSeek 官方流式翻译（推荐）",
        "OpenAI 兼容大模型",
        "离线本地演示（术语替换）",
    )

    private val ttsProviders = listOf("edge_tts", "android_tts", "siliconflow_tts", "openai_compat", "demo")
    private val ttsLabels = listOf(
        "Edge-TTS 常驻流式极速版（推荐 · 免费 ~250ms）",
        "Android 手机系统离线 TTS（零网络 · ~120ms）",
        "硅基流动 CosyVoice2 流式PCM（需余额 · 无余额自动回退Edge）",
        "OpenAI 兼容 TTS",
        "蜂鸣提示音演示",
    )

    private val duplexModes = listOf(DuplexMode.FULL_DUPLEX, DuplexMode.PTT_ASSIST)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.spDuplexMode.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            duplexModes.map { it.label }
        )
        binding.spAsrProvider.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, asrLabels)
        binding.spLlmProvider.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, llmLabels)
        binding.spTtsProvider.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, ttsLabels)

        loadSettingsIntoViews()

        binding.sbUsbOutGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val p = progress.coerceAtLeast(5)
                binding.tvUsbOutGainLabel.text = "送给手机A（USB声卡2输出）增益：$p%（建议 60%~80%，爆音时调低）"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbVadSilence.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = 180 + progress
                val tag = when {
                    ms <= 280 -> "极速对话"
                    ms <= 420 -> "均衡"
                    else -> "长句稳健"
                }
                binding.tvVadSilenceLabel.text = "VAD 停顿切句延迟：${ms}ms（$tag，越小反应越快）"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnRefreshDevices.setOnClickListener {
            controller.deviceManager.refresh()
            Toast.makeText(requireContext(), "已刷新音频设备列表", Toast.LENGTH_SHORT).show()
        }

        binding.btnToneUsb.setOnClickListener {
            val gain = binding.sbUsbOutGain.progress.coerceAtLeast(5) / 100f
            val usbOut = controller.deviceManager.resolveUsbOutput(-1)
            if (usbOut == null) {
                Toast.makeText(requireContext(), "未检测到 USB 声卡 2，请检查 OTG/Type-C 连接", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                controller.deviceManager.playTestTone(usbOut, 880.0, gain)
                Toast.makeText(requireContext(), "已向 USB 声卡 2 发送 880Hz 测试音（手机 A 应收到）", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToneLocal.setOnClickListener {
            val localOut = controller.deviceManager.resolveLocalOutput(-1, binding.swBluetoothSco.isChecked)
            viewLifecycleOwner.lifecycleScope.launch {
                controller.deviceManager.playTestTone(localOut, 523.25, 0.75f)
                Toast.makeText(requireContext(), "已向我方耳机/扬声器发送 523Hz 测试音", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnPresetSfDs.setOnClickListener {
            binding.spAsrProvider.setSelection(0)
            binding.spLlmProvider.setSelection(0)
            binding.etLlmBaseUrl.setText("https://api.deepseek.com/v1")
            binding.etLlmModel.setText("deepseek-flash")
            binding.spTtsProvider.setSelection(0)
            Toast.makeText(requireContext(), "已套用「端侧离线 SenseVoice + DeepSeek-Flash + 流式 Edge-TTS」极速预设", Toast.LENGTH_SHORT).show()
        }

        binding.btnPresetDashDs.setOnClickListener {
            binding.spAsrProvider.setSelection(2)
            binding.etAsrBaseUrl.setText("https://dashscope.aliyuncs.com/compatible-mode/v1")
            binding.etAsrModel.setText("qwen3-asr-flash")
            binding.spLlmProvider.setSelection(0)
            binding.etLlmBaseUrl.setText("https://api.deepseek.com/v1")
            binding.etLlmModel.setText("deepseek-flash")
            binding.spTtsProvider.setSelection(0)
            Toast.makeText(requireContext(), "已套用「阿里百炼 + DeepSeek-Flash + Edge-TTS」预设", Toast.LENGTH_SHORT).show()
        }

        binding.btnPresetDemo.setOnClickListener {
            binding.spAsrProvider.setSelection(4)
            binding.spLlmProvider.setSelection(2)
            binding.spTtsProvider.setSelection(1)
            Toast.makeText(requireContext(), "已套用离线演示预设", Toast.LENGTH_SHORT).show()
        }

        refreshLocalModelStatus()
        binding.btnDownloadLocalModel.setOnClickListener {
            binding.btnDownloadLocalModel.isEnabled = false
            binding.pbLocalModelDownload.visibility = View.VISIBLE
            binding.pbLocalModelDownload.progress = 0
            binding.tvLocalModelStatus.text = "正在连接镜像服务器下载 SenseVoiceSmall INT8..."
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val appCtx = requireContext().applicationContext
                    LocalSenseVoiceModelManager.downloadModel(appCtx) { pct, text ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                            _binding?.let { b ->
                                b.pbLocalModelDownload.progress = pct
                                b.tvLocalModelStatus.text = text
                            }
                        }
                    }
                    LocalSenseVoiceHolder.warmup(appCtx)
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        b.pbLocalModelDownload.visibility = View.GONE
                        b.btnDownloadLocalModel.isEnabled = true
                        refreshLocalModelStatus()
                        Toast.makeText(requireContext(), "离线模型下载并预热完成！", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        b.pbLocalModelDownload.visibility = View.GONE
                        b.btnDownloadLocalModel.isEnabled = true
                        b.tvLocalModelStatus.text = "❌ 下载失败：${e.message}"
                    }
                }
            }
        }

        binding.btnSaveSettings.setOnClickListener {
            saveAllSettings()
            Toast.makeText(requireContext(), "配置已保存并热加载生效", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestConnectivity.setOnClickListener {
            saveAllSettings()
            val eng = collectEngineSettings()
            binding.btnTestConnectivity.isEnabled = false
            binding.tvTestResult.text = "正在实测 TTS → ASR → DeepSeek 连通性，请稍候..."

            viewLifecycleOwner.lifecycleScope.launch {
                val results = controller.testEngines(eng)
                val b = _binding ?: return@launch
                b.btnTestConnectivity.isEnabled = true
                val sb = StringBuilder()
                for (r in results) {
                    val mark = if (r.ok) "✅" else "❌"
                    sb.append("$mark ${r.label} · ${r.latencyMs}ms\n   ${r.detail}\n")
                }
                b.tvTestResult.text = sb.toString().trim()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            controller.deviceManager.snapshot.collectLatest { snap ->
                val b = _binding ?: return@collectLatest
                val inNames = snap.inputs.joinToString("、") { "${it.name}[${it.typeLabel}]" }.ifEmpty { "无" }
                val outNames = snap.outputs.joinToString("、") { "${it.name}[${it.typeLabel}]" }.ifEmpty { "无" }
                val usbState = if (snap.hasUsbInput && snap.hasUsbOutput) "✅ USB 声卡 2 已接入（收发完整）" else "⚠️ 尚未检测到 USB 声卡 2（请插 OTG/Type-C）"
                b.tvDetectedDevices.text = "$usbState\n输入：$inNames\n输出：$outNames"
            }
        }
    }

    private fun loadSettingsIntoViews() {
        val audio = controller.settings.loadAudio()
        val eng = controller.settings.loadEngines()

        binding.spDuplexMode.setSelection(duplexModes.indexOf(audio.duplexMode).coerceAtLeast(0))
        binding.swBluetoothSco.isChecked = audio.useBluetoothSco
        val pct = (audio.usbOutputGain * 100f).toInt().coerceIn(5, 100)
        binding.sbUsbOutGain.progress = pct
        binding.tvUsbOutGainLabel.text = "送给手机A（USB声卡2输出）增益：$pct%（建议 60%~80%，爆音时调低）"

        val vadMs = audio.vadSilenceMs.coerceIn(180, 600)
        binding.sbVadSilence.progress = vadMs - 180
        val vadTag = when {
            vadMs <= 280 -> "极速对话"
            vadMs <= 420 -> "均衡"
            else -> "长句稳健"
        }
        binding.tvVadSilenceLabel.text = "VAD 停顿切句延迟：${vadMs}ms（$vadTag，越小反应越快）"

        binding.spAsrProvider.setSelection(asrProviders.indexOf(eng.asrProvider).coerceAtLeast(0))
        binding.etAsrBaseUrl.setText(eng.asrBaseUrl)
        binding.etAsrModel.setText(eng.asrModel)
        binding.etAsrApiKey.setText(eng.asrApiKey)

        binding.spLlmProvider.setSelection(llmProviders.indexOf(eng.llmProvider).coerceAtLeast(0))
        binding.etLlmBaseUrl.setText(eng.llmBaseUrl)
        binding.etLlmModel.setText(eng.llmModel)
        binding.etLlmApiKey.setText(eng.llmApiKey)

        binding.spTtsProvider.setSelection(ttsProviders.indexOf(eng.ttsProvider).coerceAtLeast(0))
        binding.etTtsVoiceZh.setText(eng.ttsVoiceZh)
        binding.etTtsVoiceEn.setText(eng.ttsVoiceEn)
        binding.etTtsRate.setText(eng.ttsRate)
    }

    private fun refreshLocalModelStatus() {
        val b = _binding ?: return
        val st = LocalSenseVoiceModelManager.getStatus(requireContext())
        b.tvLocalModelStatus.text = st.summary
        b.btnDownloadLocalModel.text = if (st.ready) {
            "本地离线模型已就绪（点此可重新下载校验）"
        } else {
            "一键下载本地离线语音模型（~226MB · 永久免费）"
        }
    }

    private fun collectEngineSettings(): EngineSettings {
        val prev = controller.settings.loadEngines()
        return prev.copy(
            asrProvider = asrProviders.getOrElse(binding.spAsrProvider.selectedItemPosition) { "local_sensevoice" },
            asrBaseUrl = binding.etAsrBaseUrl.text.toString().trim().ifEmpty { "https://api.siliconflow.cn/v1" },
            asrModel = binding.etAsrModel.text.toString().trim().ifEmpty { "FunAudioLLM/SenseVoiceSmall" },
            asrApiKey = binding.etAsrApiKey.text.toString().trim(),
            llmProvider = llmProviders.getOrElse(binding.spLlmProvider.selectedItemPosition) { "deepseek" },
            llmBaseUrl = binding.etLlmBaseUrl.text.toString().trim().ifEmpty { "https://api.deepseek.com/v1" },
            llmModel = binding.etLlmModel.text.toString().trim().ifEmpty { "deepseek-flash" },
            llmApiKey = binding.etLlmApiKey.text.toString().trim(),
            ttsProvider = ttsProviders.getOrElse(binding.spTtsProvider.selectedItemPosition) { "edge_tts" },
            ttsVoiceZh = binding.etTtsVoiceZh.text.toString().trim().ifEmpty { "zh-CN-XiaoxiaoNeural" },
            ttsVoiceEn = binding.etTtsVoiceEn.text.toString().trim().ifEmpty { "en-US-AriaNeural" },
            ttsRate = binding.etTtsRate.text.toString().trim().ifEmpty { "+15%" },
        )
    }

    private fun saveAllSettings() {
        val prevAudio = controller.settings.loadAudio()
        val newAudio = prevAudio.copy(
            duplexMode = duplexModes.getOrElse(binding.spDuplexMode.selectedItemPosition) { DuplexMode.FULL_DUPLEX },
            useBluetoothSco = binding.swBluetoothSco.isChecked,
            usbOutputGain = binding.sbUsbOutGain.progress.coerceAtLeast(5) / 100f,
            vadSilenceMs = (180 + binding.sbVadSilence.progress).coerceIn(180, 600),
        )
        controller.settings.saveAudio(newAudio)
        controller.settings.saveEngines(collectEngineSettings())
        controller.reloadEngines()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
