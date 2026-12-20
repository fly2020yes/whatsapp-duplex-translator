package com.trade.whatsapptranslator.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.trade.whatsapptranslator.R
import com.trade.whatsapptranslator.core.DuplexCallController
import com.trade.whatsapptranslator.core.LiveUtterance
import com.trade.whatsapptranslator.databinding.FragmentCallBinding
import com.trade.whatsapptranslator.databinding.ItemUtteranceBinding
import com.trade.whatsapptranslator.knowledge.TradeProfile
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class CallFragment : Fragment() {

    private var _binding: FragmentCallBinding? = null
    private val binding get() = _binding!!
    private val controller: DuplexCallController
        get() = (requireActivity() as MainActivity).controller

    private var profiles: List<TradeProfile> = emptyList()
    private val langCodes = listOf("en", "es", "fr", "de", "ar", "ru", "ja", "ko", "pt")
    private val langLabels = listOf("英语 EN", "西语 ES", "法语 FR", "德语 DE", "阿语 AR", "俄语 RU", "日语 JA", "韩语 KO", "葡语 PT")
    private var suppressSpinner = true

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCallBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupSelectors()

        binding.btnStartCall.setOnClickListener { controller.startTranslating() }
        binding.btnLoopback.setOnClickListener { controller.startLoopbackTest() }
        binding.btnStopCall.setOnClickListener { controller.stopAll() }
        binding.tvClearHistory.setOnClickListener { controller.clearHistory() }

        binding.cbMuteAb.setOnCheckedChangeListener { _, checked ->
            controller.audioEngine.setMute("A_to_B", checked)
        }
        binding.cbMuteBa.setOnCheckedChangeListener { _, checked ->
            controller.audioEngine.setMute("B_to_A", checked)
        }

        binding.btnPttTalk.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    controller.audioEngine.setPttPressed(true)
                    binding.btnPttTalk.text = "正在录音... 松开发送翻译给外商"
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    controller.audioEngine.setPttPressed(false)
                    binding.btnPttTalk.text = "按住说话（我方中文 → 播给手机A外商）"
                    true
                }
                else -> false
            }
        }

        binding.btnSimAb.setOnClickListener {
            val txt = binding.etSimInput.text.toString().trim()
                .ifEmpty { "What is your m o cute and eff oh bee Shenzhen price?" }
            binding.etSimInput.setText("")
            controller.simulateText("A_to_B", txt, playOut = true)
            Toast.makeText(requireContext(), "已模拟外商说话(A→B)", Toast.LENGTH_SHORT).show()
        }

        binding.btnSimBa.setOnClickListener {
            val txt = binding.etSimInput.text.toString().trim()
                .ifEmpty { "开模费两千美金，大货满五千件可以退还" }
            binding.etSimInput.setText("")
            controller.simulateText("B_to_A", txt, playOut = true)
            Toast.makeText(requireContext(), "已模拟我方说话(B→A)", Toast.LENGTH_SHORT).show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            controller.telemetry.collectLatest { tel ->
                val b = _binding ?: return@collectLatest
                b.btnStartCall.isEnabled = !tel.running
                b.btnLoopback.isEnabled = !tel.running
                b.btnStopCall.isEnabled = tel.running
                b.tvCallStatusNote.text = tel.statusNote

                val usbPct = ((tel.usbInDb + 60f) / 60f * 100f).roundToInt().coerceIn(0, 100)
                val locPct = ((tel.localInDb + 60f) / 60f * 100f).roundToInt().coerceIn(0, 100)
                b.pbUsbVu.progress = usbPct
                b.pbLocalVu.progress = locPct
                val usbWarn = if (tel.usbInClip) " 爆音!" else ""
                val locWarn = if (tel.localInClip) " 爆音!" else ""
                b.tvUsbVuLabel.text = "USB收外商 ${tel.usbInDb.roundToInt()}dB$usbWarn"
                b.tvLocalVuLabel.text = "我方麦输入 ${tel.localInDb.roundToInt()}dB$locWarn"

                b.btnPttTalk.visibility = if (tel.activeMode == "ptt_assist") View.VISIBLE else View.GONE
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            controller.utterances.collectLatest { list ->
                renderUtterances(list)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        setupSelectors()
        controller.loadRecentLogs()
    }

    private fun setupSelectors() {
        suppressSpinner = true
        val chCfg = controller.settings.loadChannels()
        profiles = controller.db.listProfiles()

        val profNames = profiles.map { it.name }
        binding.spCallProfile.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, profNames)
        val pIdx = profiles.indexOfFirst { it.id == chCfg.activeProfileId }.coerceAtLeast(0)
        binding.spCallProfile.setSelection(pIdx)

        binding.spClientLang.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, langLabels)
        val lIdx = langCodes.indexOf(chCfg.clientLang).coerceAtLeast(0)
        binding.spClientLang.setSelection(lIdx)

        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                val cur = controller.settings.loadChannels()
                val selProf = profiles.getOrNull(binding.spCallProfile.selectedItemPosition)?.id ?: 1L
                val selLang = langCodes.getOrNull(binding.spClientLang.selectedItemPosition) ?: "en"
                controller.settings.saveChannels(cur.copy(activeProfileId = selProf, clientLang = selLang))
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.spCallProfile.onItemSelectedListener = listener
        binding.spClientLang.onItemSelectedListener = listener
        binding.spCallProfile.post { suppressSpinner = false }
    }

    private fun renderUtterances(list: List<LiveUtterance>) {
        val container = _binding?.llSubtitles ?: return
        container.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())

        if (list.isEmpty()) {
            val empty = android.widget.TextView(requireContext()).apply {
                text = "暂无通话字幕。\n可先在底部输入一句外贸英文点「测A→B」，或插好 USB 声卡后点「开始双工翻译」。"
                setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
                textSize = 13f
                setPadding(8, 24, 8, 24)
            }
            container.addView(empty)
            return
        }

        for (item in list.take(30)) {
            val card = ItemUtteranceBinding.inflate(inflater, container, false)
            val log = item.log
            val isAb = log.channel == "A_to_B"
            card.tvUttChannel.text = if (isAb) "外商 A → 我方 B" else "我方 B → 外商 A"
            card.tvUttChannel.setBackgroundColor(
                ContextCompat.getColor(requireContext(), if (isAb) R.color.badge_ab_bg else R.color.badge_ba_bg)
            )
            card.tvUttChannel.setTextColor(
                ContextCompat.getColor(requireContext(), if (isAb) R.color.accent_blue else R.color.brand_green)
            )

            val metaParts = ArrayList<String>()
            item.timings?.let { t ->
                metaParts.add("首音${t.firstAudioMs}ms (ASR ${t.asrMs} / LLM ${t.llmMs} / TTS ${t.ttsMs})")
            } ?: run {
                if (log.latencyMs > 0) metaParts.add("${log.latencyMs}ms")
            }
            if (item.exactMemoryHit) metaParts.add("★原句直出")
            if (log.createdAt.length >= 19) metaParts.add(log.createdAt.substring(11, 19))
            card.tvUttMeta.text = metaParts.joinToString(" · ")

            val srcLine = if (log.asrRaw.isNotBlank() && log.asrRaw != log.asrCorrected) {
                "原文：${log.asrCorrected}  (原识别：${log.asrRaw})"
            } else {
                "原文：${log.asrCorrected}"
            }
            card.tvUttSource.text = srcLine
            card.tvUttTranslated.text = log.translatedText

            if (log.matchedTermsSummary.isNotBlank()) {
                card.tvUttTerms.visibility = View.VISIBLE
                card.tvUttTerms.text = "命中术语：${log.matchedTermsSummary}"
            } else {
                card.tvUttTerms.visibility = View.GONE
            }

            card.btnUttFlag.text = if (log.flagged) "★ 已标错" else "标错"
            card.btnUttFlag.setTextColor(
                ContextCompat.getColor(requireContext(), if (log.flagged) R.color.accent_red else R.color.accent_amber)
            )
            card.btnUttFlag.setOnClickListener { controller.toggleFlag(log.id) }

            container.addView(card.root)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
