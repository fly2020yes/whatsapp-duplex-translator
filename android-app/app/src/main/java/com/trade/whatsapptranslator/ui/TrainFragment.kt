package com.trade.whatsapptranslator.ui

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.trade.whatsapptranslator.R
import com.trade.whatsapptranslator.audio.AudioCodec
import com.trade.whatsapptranslator.core.DuplexCallController
import com.trade.whatsapptranslator.databinding.FragmentTrainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class TrainFragment : Fragment() {

    private var _binding: FragmentTrainBinding? = null
    private val binding get() = _binding!!
    private val controller: DuplexCallController
        get() = (requireActivity() as MainActivity).controller

    private val dirLabels = listOf(
        "外商英语 → 中文 (EN → ZH)",
        "我方中文 → 英语 (ZH → EN)",
        "外商西语 → 中文 (ES → ZH)",
        "我方中文 → 西语 (ZH → ES)",
    )
    private val dirPairs = listOf("en" to "zh", "zh" to "en", "es" to "zh", "zh" to "es")

    private val recording = AtomicBoolean(false)
    private var recordThread: Thread? = null
    private val recordedChunks = ArrayList<ShortArray>()
    private var currentAudioPath: String = ""
    private var currentReviewLogId: Long? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importAudioUri(uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentTrainBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.spTrainDir.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, dirLabels)

        binding.btnTrainRecord.setOnClickListener {
            if (recording.get()) stopRecordingAndAnalyze() else startRecording()
        }

        binding.btnTrainImport.setOnClickListener {
            filePicker.launch(arrayOf("audio/*"))
        }

        binding.btnTrainCommit.setOnClickListener {
            commitAnnotation()
        }

        refreshFlaggedList()
    }

    override fun onResume() {
        super.onResume()
        refreshFlaggedList()
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (controller.telemetry.value.running) {
            Toast.makeText(requireContext(), "请先停止实时通话，再录入日常语音", Toast.LENGTH_SHORT).show()
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            AudioCodec.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Throwable) {
            Toast.makeText(requireContext(), "无法打开麦克风：${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            Toast.makeText(requireContext(), "麦克风初始化失败，请检查录音权限", Toast.LENGTH_LONG).show()
            return
        }

        recordedChunks.clear()
        recording.set(true)
        binding.btnTrainRecord.text = "停止录音并试识别"
        binding.tvTrainStatus.text = "正在录音中... 请对着手机说出日常遇到的口音或外贸行话"

        recordThread = Thread({
            val buf = ShortArray(640)
            try {
                rec.startRecording()
                while (recording.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        synchronized(recordedChunks) {
                            recordedChunks.add(buf.copyOf(n))
                        }
                    }
                }
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
        }, "Train-Recorder").apply { start() }
    }

    private fun stopRecordingAndAnalyze() {
        recording.set(false)
        runCatching { recordThread?.join(500) }
        binding.btnTrainRecord.text = "开始录音"

        val pcm = synchronized(recordedChunks) {
            val total = recordedChunks.sumOf { it.size }
            val arr = ShortArray(total)
            var off = 0
            for (c in recordedChunks) {
                System.arraycopy(c, 0, arr, off, c.size)
                off += c.size
            }
            recordedChunks.clear()
            arr
        }
        if (pcm.size < AudioCodec.SAMPLE_RATE / 4) {
            binding.tvTrainStatus.text = "录音过短，请重试"
            return
        }
        runAnalysis(pcm)
    }

    private fun importAudioUri(uri: Uri) {
        binding.tvTrainStatus.text = "正在解码音频文件（支持 WAV/MP3/M4A/OGG/AMR）..."
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val pcm = withContext(Dispatchers.IO) {
                    val tmp = File(requireContext().cacheDir, "import_${System.currentTimeMillis()}.audio")
                    requireContext().contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("无法读取所选文件")
                    try {
                        AudioCodec.decodeAudioFileToPcm16(tmp, AudioCodec.SAMPLE_RATE)
                    } finally {
                        runCatching { tmp.delete() }
                    }
                }
                if (pcm.isEmpty()) {
                    binding.tvTrainStatus.text = "音频内容为空或格式不受支持"
                    return@launch
                }
                runAnalysis(pcm)
            } catch (e: Throwable) {
                binding.tvTrainStatus.text = "音频导入失败：${e.message}"
            }
        }
    }

    private fun runAnalysis(pcm: ShortArray) {
        val (srcLang, tgtLang) = dirPairs.getOrElse(binding.spTrainDir.selectedItemPosition) { "en" to "zh" }
        val profileId = controller.settings.loadChannels().activeProfileId
        binding.tvTrainStatus.text = "正在调用 ASR 与大模型试识别试翻译..."

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val res = controller.analyzeAudioForTraining(pcm, profileId, srcLang, tgtLang)
                val b = _binding ?: return@launch
                currentAudioPath = res.audioPath
                currentReviewLogId = null
                b.etTrainAsrRaw.setText(res.asrRaw)
                b.etTrainSourceCorrect.setText(res.asrCorrected)
                b.etTrainTargetAnswer.setText(res.predictedTranslation)
                val durStr = String.format(Locale.US, "%.1f", res.durationSec)
                b.tvTrainStatus.text = "分析完成（${durStr}s · 命中 ${res.matchedTermsCount} 条术语），请核对并修改标准答案后提交"
            } catch (e: Throwable) {
                _binding?.tvTrainStatus?.text = "分析失败：${e.message}"
            }
        }
    }

    private fun commitAnnotation() {
        val asrRaw = binding.etTrainAsrRaw.text.toString().trim()
        val srcCorrect = binding.etTrainSourceCorrect.text.toString().trim()
        val tgtAnswer = binding.etTrainTargetAnswer.text.toString().trim()
        if (srcCorrect.isEmpty() || tgtAnswer.isEmpty()) {
            Toast.makeText(requireContext(), "请填写「正确原文」与「标准答案译文」", Toast.LENGTH_SHORT).show()
            return
        }

        val (srcLang, tgtLang) = dirPairs.getOrElse(binding.spTrainDir.selectedItemPosition) { "en" to "zh" }
        val profileId = controller.settings.loadChannels().activeProfileId

        controller.db.addMemory(
            profileId = profileId,
            sourceLang = srcLang,
            targetLang = tgtLang,
            asrRaw = asrRaw.ifEmpty { srcCorrect },
            sourceText = srcCorrect,
            targetText = tgtAnswer,
            audioPath = currentAudioPath,
            tags = "日常录入",
            notes = "手机B现场标准答案",
        )

        var addedHotwords = 0
        if (binding.cbAutoExtractHotwords.isChecked && asrRaw.isNotBlank() && asrRaw != srcCorrect) {
            val suggestions = controller.retriever.extractCorrectionSuggestions(asrRaw, srcCorrect)
            for (fix in suggestions) {
                controller.db.addHotword(profileId, srcLang, fix.wrong, fix.correct, "自动比对提炼")
                addedHotwords++
            }
        }

        var addedGlossary = 0
        val glossaryLines = binding.etTrainGlossaryPairs.text.toString().lines()
        for (line in glossaryLines) {
            val cleaned = line.trim()
            if (cleaned.isEmpty()) continue
            val sep = when {
                "=" in cleaned -> "="
                "->" in cleaned -> "->"
                "=>" in cleaned -> "=>"
                "：" in cleaned -> "："
                else -> null
            } ?: continue
            val parts = cleaned.split(sep, limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                controller.db.addGlossary(profileId, srcLang, tgtLang, parts[0].trim(), parts[1].trim(), "语料提炼")
                addedGlossary++
            }
        }

        currentReviewLogId?.let {
            controller.db.markCallLogReviewed(it)
            currentReviewLogId = null
        }

        binding.etTrainAsrRaw.setText("")
        binding.etTrainSourceCorrect.setText("")
        binding.etTrainTargetAnswer.setText("")
        binding.etTrainGlossaryPairs.setText("")
        currentAudioPath = ""

        val summary = "已入库！新增 1 条标准句对 + $addedHotwords 条口音热词 + $addedGlossary 条术语（下次通话立刻生效）"
        binding.tvTrainStatus.text = summary
        Toast.makeText(requireContext(), summary, Toast.LENGTH_LONG).show()
        refreshFlaggedList()
    }

    private fun refreshFlaggedList() {
        val container = _binding?.llFlaggedLogs ?: return
        container.removeAllViews()
        val flagged = controller.db.listCallLogs(flaggedOnly = true, limit = 30).filter { !it.reviewed }
        if (flagged.isEmpty()) {
            container.addView(TextView(requireContext()).apply {
                text = "暂无待复盘标错记录。通话中点击任意字幕右上角「标错」，即可集中到这里录入标准答案。"
                setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
                textSize = 12f
                setPadding(4, 10, 4, 16)
            })
            return
        }

        for (log in flagged) {
            val card = MaterialCardView(requireContext()).apply {
                setCardBackgroundColor(ContextCompat.getColor(requireContext(), R.color.bg_card))
                radius = 24f
                strokeColor = ContextCompat.getColor(requireContext(), R.color.stroke_subtle)
                strokeWidth = 2
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }
            val tv = TextView(requireContext()).apply {
                val dir = if (log.channel == "A_to_B") "外商A→我方B" else "我方B→外商A"
                text = "[$dir · ${log.sourceLang}→${log.targetLang}]\n原文：${log.asrCorrected}\n当时译文：${log.translatedText}\n👉 点此载入上方表单给出标准答案"
                setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
                textSize = 12f
                setPadding(24, 20, 24, 20)
            }
            card.addView(tv)
            card.setOnClickListener {
                currentReviewLogId = log.id
                currentAudioPath = log.audioPath
                val dirIdx = dirPairs.indexOfFirst { it.first == log.sourceLang && it.second == log.targetLang }
                if (dirIdx >= 0) binding.spTrainDir.setSelection(dirIdx)
                binding.etTrainAsrRaw.setText(log.asrRaw)
                binding.etTrainSourceCorrect.setText(log.asrCorrected)
                binding.etTrainTargetAnswer.setText(log.translatedText)
                binding.tvTrainStatus.text = "已载入标错记录 #${log.id}，请修改为标准答案后点击提交"
            }
            container.addView(card)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        recording.set(false)
        _binding = null
    }
}
