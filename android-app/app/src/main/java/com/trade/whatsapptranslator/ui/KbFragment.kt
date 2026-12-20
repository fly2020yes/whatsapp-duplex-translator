package com.trade.whatsapptranslator.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.card.MaterialCardView
import com.trade.whatsapptranslator.R
import com.trade.whatsapptranslator.core.DuplexCallController
import com.trade.whatsapptranslator.databinding.FragmentKbBinding
import com.trade.whatsapptranslator.knowledge.TradeProfile

class KbFragment : Fragment() {

    private var _binding: FragmentKbBinding? = null
    private val binding get() = _binding!!
    private val controller: DuplexCallController
        get() = (requireActivity() as MainActivity).controller

    private var profiles: List<TradeProfile> = emptyList()
    private var activeTab = "glossary" // glossary | hotwords | memory | tts
    private var suppressSpinner = true

    private val langDirLabels = listOf("EN → ZH", "ZH → EN", "EN", "ZH", "ES → ZH", "ZH → ES")
    private val langDirPairs = listOf("en" to "zh", "zh" to "en", "en" to "en", "zh" to "zh", "es" to "zh", "zh" to "es")

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentKbBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.spKbLangDir.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, langDirLabels)

        binding.btnKbNewProfile.setOnClickListener { showCreateProfileDialog() }
        binding.btnKbTabGlossary.setOnClickListener { switchTab("glossary") }
        binding.btnKbTabHotwords.setOnClickListener { switchTab("hotwords") }
        binding.btnKbTabMemory.setOnClickListener { switchTab("memory") }
        binding.btnKbTabTts.setOnClickListener { switchTab("tts") }
        binding.btnKbAddItem.setOnClickListener { addItem() }

        loadProfilesAndRefresh()
    }

    override fun onResume() {
        super.onResume()
        loadProfilesAndRefresh()
    }

    private fun currentProfileId(): Long =
        profiles.getOrNull(binding.spKbProfile.selectedItemPosition)?.id
            ?: controller.settings.loadChannels().activeProfileId

    private fun loadProfilesAndRefresh() {
        suppressSpinner = true
        profiles = controller.db.listProfiles()
        val chCfg = controller.settings.loadChannels()
        binding.spKbProfile.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            profiles.map { "${it.name}${if (it.industry.isNotBlank()) " (${it.industry})" else ""}" }
        )
        val idx = profiles.indexOfFirst { it.id == chCfg.activeProfileId }.coerceAtLeast(0)
        binding.spKbProfile.setSelection(idx)
        binding.spKbProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                val sel = profiles.getOrNull(pos)?.id ?: 1L
                controller.settings.saveChannels(controller.settings.loadChannels().copy(activeProfileId = sel))
                refreshCurrentTab()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.spKbProfile.post { suppressSpinner = false }
        switchTab(activeTab)
    }

    private fun switchTab(tab: String) {
        activeTab = tab
        when (tab) {
            "glossary" -> {
                binding.tvKbAddTitle.text = "新增外贸术语词典（翻译强制命中）"
                binding.etKbField1.hint = "原词（如：开模费 / MOQ）"
                binding.etKbField2.hint = "标准译词（如：tooling cost / 起订量）"
            }
            "hotwords" -> {
                binding.tvKbAddTitle.text = "新增口音纠错热词（识别后毫秒级纠偏）"
                binding.etKbField1.hint = "误识别短语（如：m o cute，可留空）"
                binding.etKbField2.hint = "正确专业词（如：MOQ）"
            }
            "memory" -> {
                binding.tvKbAddTitle.text = "新增标准问答句对（原句 0 延迟直出）"
                binding.etKbField1.hint = "原句（如：尾款见提单复印件）"
                binding.etKbField2.hint = "明确标准译文"
            }
            "tts" -> {
                binding.tvKbAddTitle.text = "新增 TTS 读音规则（防止缩写乱读）"
                binding.etKbField1.hint = "缩写词（如：FOB / B/L）"
                binding.etKbField2.hint = "播报读法（如：F O B / bill of lading）"
            }
        }
        refreshCurrentTab()
    }

    private fun addItem() {
        val f1 = binding.etKbField1.text.toString().trim()
        val f2 = binding.etKbField2.text.toString().trim()
        val (srcLang, tgtLang) = langDirPairs.getOrElse(binding.spKbLangDir.selectedItemPosition) { "en" to "zh" }
        val pid = currentProfileId()

        if (f2.isEmpty() || (activeTab != "hotwords" && f1.isEmpty())) {
            Toast.makeText(requireContext(), "请把内容填写完整再添加", Toast.LENGTH_SHORT).show()
            return
        }

        when (activeTab) {
            "glossary" -> controller.db.addGlossary(pid, srcLang, tgtLang, f1, f2, "自定义术语")
            "hotwords" -> controller.db.addHotword(pid, srcLang, f1, f2, "手动添加")
            "memory" -> controller.db.addMemory(pid, srcLang, tgtLang, f1, f1, f2, tags = "手动录入")
            "tts" -> controller.db.addTtsRule(pid, srcLang, f1, f2, "手动添加")
        }
        binding.etKbField1.setText("")
        binding.etKbField2.setText("")
        Toast.makeText(requireContext(), "已保存，立即生效", Toast.LENGTH_SHORT).show()
        refreshCurrentTab()
    }

    private fun refreshCurrentTab() {
        val pid = currentProfileId()
        val stats = controller.db.stats(pid)
        binding.tvKbStats.text =
            "术语：${stats.glossaryCount} · 口音热词：${stats.hotwordsCount} · 标准句对：${stats.memoryCount} · 读音：${stats.ttsRulesCount} · 待复盘：${stats.flaggedPendingCount}"

        val container = binding.llKbItems
        container.removeAllViews()

        when (activeTab) {
            "glossary" -> {
                for (g in controller.db.listGlossary(pid)) {
                    addRowCard(
                        title = "${g.sourceTerm}  →  ${g.targetTerm}",
                        sub = "${g.sourceLang}→${g.targetLang} · ${g.category}${if (g.notes.isNotBlank()) " · ${g.notes}" else ""}",
                        onDelete = { controller.db.deleteGlossary(g.id); refreshCurrentTab() }
                    )
                }
            }
            "hotwords" -> {
                for (h in controller.db.listHotwords(pid)) {
                    val t = if (h.wrongPhrase.isNotBlank()) "${h.wrongPhrase}  →  ${h.correctTerm}" else "热词提示：${h.correctTerm}"
                    addRowCard(
                        title = t,
                        sub = "${h.lang}${if (h.notes.isNotBlank()) " · ${h.notes}" else ""}",
                        onDelete = { controller.db.deleteHotword(h.id); refreshCurrentTab() }
                    )
                }
            }
            "memory" -> {
                for (m in controller.db.listMemory(pid)) {
                    addRowCard(
                        title = m.targetText,
                        sub = "原句(${m.sourceLang}→${m.targetLang})：${m.sourceText}",
                        onDelete = { controller.db.deleteMemory(m.id); refreshCurrentTab() }
                    )
                }
            }
            "tts" -> {
                for (r in controller.db.listTtsRules(pid)) {
                    addRowCard(
                        title = "${r.term}  🔊  ${r.spokenForm}",
                        sub = "${r.lang}${if (r.notes.isNotBlank()) " · ${r.notes}" else ""}",
                        onDelete = { controller.db.deleteTtsRule(r.id); refreshCurrentTab() }
                    )
                }
            }
        }
    }

    private fun addRowCard(title: String, sub: String, onDelete: () -> Unit) {
        val ctx = requireContext()
        val card = MaterialCardView(ctx).apply {
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_card))
            radius = 20f
            strokeColor = ContextCompat.getColor(ctx, R.color.stroke_subtle)
            strokeWidth = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12 }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 18, 20, 18)
        }
        val left = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(ctx).apply {
            text = title
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 13f
        })
        left.addView(TextView(ctx).apply {
            text = sub
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            textSize = 11f
        })
        val del = TextView(ctx).apply {
            text = "删除"
            setTextColor(ContextCompat.getColor(ctx, R.color.accent_red))
            textSize = 12f
            setPadding(16, 8, 8, 8)
            setOnClickListener { onDelete() }
        }
        row.addView(left)
        row.addView(del)
        card.addView(row)
        binding.llKbItems.addView(card)
    }

    private fun showCreateProfileDialog() {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(ctx).apply { hint = "档案名称（如：德国五金客户 / 汽配线）" }
        val etIndustry = EditText(ctx).apply { hint = "行业领域（如：CNC机械 / 纺织服装）" }
        box.addView(etName)
        box.addView(etIndustry)

        AlertDialog.Builder(ctx)
            .setTitle("新建客户 / 产品线知识档案")
            .setView(box)
            .setPositiveButton("创建") { _, _ ->
                val name = etName.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                runCatching {
                    val newId = controller.db.createProfile(name, etIndustry.text.toString().trim(), "")
                    controller.settings.saveChannels(controller.settings.loadChannels().copy(activeProfileId = newId))
                    loadProfilesAndRefresh()
                    Toast.makeText(ctx, "已创建并切换至「$name」", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(ctx, "创建失败（可能重名）：${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
