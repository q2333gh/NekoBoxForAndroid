package io.nekohasekai.sagernet.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import org.json.JSONObject

class RuleOverviewFragment : ToolbarFragment(R.layout.layout_rule_overview) {

    private data class EffectiveRule(val index: Int, val payload: String, val action: String)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.rule_overview_title)
        val host = activity as? MainActivity
        runOnDefaultDispatcher {
            val rules = runCatching { ProfileManager.getRules() }.getOrDefault(emptyList())
            val effective = runCatching {
                host?.connection?.service?.effectiveRouteRules()
            }.getOrNull()?.let(::parseEffectiveRules)
            onMainDispatcher {
                if (isAdded) renderRules(rules, effective)
            }
        }
    }

    private fun parseEffectiveRules(raw: String): List<EffectiveRule> {
        val arr = runCatching { JSONObject(raw).optJSONArray("rules") }.getOrNull() ?: return emptyList()
        val list = ArrayList<EffectiveRule>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            list.add(
                EffectiveRule(
                    obj.optInt("index", i),
                    obj.optString("payload"),
                    obj.optString("action"),
                )
            )
        }
        return list
    }

    private fun renderRules(rules: List<RuleEntity>, effective: List<EffectiveRule>?) {
        val content = view?.findViewById<LinearLayout>(R.id.rule_overview_content) ?: return
        content.removeAllViews()

        val managed = rules.filter { it.name.startsWith("[nbx] ") }
        val whitelistRules = managed.filter { it.name.startsWith("[nbx] whitelist") }
        val blacklistRules = managed.filter { it.name.startsWith("[nbx] blacklist") }

        val nonManaged = rules.filter { !it.name.startsWith("[nbx] ") }
        val chinaRules = nonManaged.filter { containsToken(it.domains, "geosite:cn") || containsToken(it.ip, "geoip:cn") }
        val remaining = nonManaged.filter { it !in chinaRules }
        val blockRules = remaining.filter { it.outbound == -2L }
        val otherRules = remaining.filter { it.outbound != -2L }

        addManagedSection(
            content,
            getString(R.string.rule_overview_whitelist),
            getString(R.string.rule_overview_whitelist_desc),
            whitelistRules,
        )
        addManagedSection(
            content,
            getString(R.string.rule_overview_blacklist),
            getString(R.string.rule_overview_blacklist_desc),
            blacklistRules,
        )
        addManagedSection(
            content,
            getString(R.string.rule_overview_china),
            getString(R.string.rule_overview_china_desc),
            chinaRules,
        )
        addRuleSection(
            content,
            getString(R.string.rule_overview_block_other),
            getString(R.string.rule_overview_block_other_desc),
            blockRules + otherRules,
            getString(R.string.rule_overview_no_other),
        )
        addEffectiveSection(content, effective)
    }

    private fun addManagedSection(
        content: LinearLayout,
        title: String,
        baseSubtitle: String,
        rules: List<RuleEntity>,
    ) {
        val entries = ArrayList<String>()
        var hasDisabled = false
        for (rule in rules) {
            if (!rule.enabled) hasDisabled = true
            for (token in splitTokens(rule.domains)) entries.add("• $token")
            for (token in splitTokens(rule.ip)) entries.add("• $token")
        }
        var subtitle = baseSubtitle
        if (hasDisabled) subtitle += " · " + getString(R.string.rule_overview_disabled)
        addSection(content, title, subtitle, entries, getString(R.string.rule_overview_empty))
    }

    private fun addRuleSection(
        content: LinearLayout,
        title: String,
        subtitle: String,
        rules: List<RuleEntity>,
        emptyText: String,
    ) {
        val entries = ArrayList<String>()
        for (rule in rules) {
            val disabled = if (rule.enabled) "" else " · " + getString(R.string.rule_overview_disabled)
            entries.add("• ${rule.displayName()} → ${rule.displayOutbound()}$disabled")
            val detail = describeRule(rule)
            if (detail.isNotEmpty()) entries.add("    $detail")
        }
        addSection(content, title, subtitle, entries, emptyText)
    }

    private fun describeRule(rule: RuleEntity): String {
        val parts = ArrayList<String>()
        if (rule.domains.isNotBlank()) parts.add(rule.domains.replace('\n', ' ').trim())
        if (rule.ip.isNotBlank()) parts.add(rule.ip.replace('\n', ' ').trim())
        if (rule.port.isNotBlank()) parts.add("port=${rule.port.trim()}")
        if (rule.sourcePort.isNotBlank()) parts.add("src_port=${rule.sourcePort.trim()}")
        if (rule.network.isNotBlank()) parts.add("network=${rule.network.trim()}")
        if (rule.protocol.isNotBlank()) parts.add("protocol=${rule.protocol.trim()}")
        if (rule.source.isNotBlank()) parts.add("src_ip=${rule.source.trim()}")
        if (rule.packages.isNotEmpty()) parts.add("apps=${rule.packages.size}")
        return parts.joinToString(" · ")
    }

    private fun addEffectiveSection(content: LinearLayout, effective: List<EffectiveRule>?) {
        val entries = ArrayList<String>()
        if (effective == null) {
            entries.add(getString(R.string.rule_overview_effective_unavailable))
        } else if (effective.isEmpty()) {
            entries.add(getString(R.string.rule_overview_effective_empty))
        } else {
            for (rule in effective) {
                val action = friendlyAction(rule.action)
                val payload = rule.payload.trim()
                entries.add(
                    if (payload.isEmpty()) "#${rule.index} [$action]"
                    else "#${rule.index} [$action] $payload"
                )
            }
        }
        addSection(
            content,
            getString(R.string.rule_overview_effective),
            getString(R.string.rule_overview_effective_desc),
            entries,
        )
    }

    private fun friendlyAction(action: String): String {
        return when {
            action == "route(proxy)" -> getString(R.string.rule_overview_target_proxy)
            action == "route(bypass)" || action == "route(direct)" -> getString(R.string.rule_overview_target_direct)
            action == "reject" -> getString(R.string.rule_overview_target_block)
            action == "sniff" -> getString(R.string.rule_overview_action_sniff)
            action == "hijack-dns" -> getString(R.string.rule_overview_action_hijack_dns)
            action == "resolve" -> getString(R.string.rule_overview_action_resolve)
            action.startsWith("route(") -> action.removePrefix("route(").removeSuffix(")")
            else -> action
        }
    }

    private fun addSection(
        content: LinearLayout,
        title: String,
        subtitle: String,
        entries: List<String>,
        emptyText: String? = null,
    ) {
        val section = layoutInflater.inflate(R.layout.layout_rule_overview_section, content, false)
        section.findViewById<TextView>(R.id.section_title).text = title
        val subtitleView = section.findViewById<TextView>(R.id.section_subtitle)
        subtitleView.text = subtitle
        val items = section.findViewById<LinearLayout>(R.id.section_items)
        val rows = entries.ifEmpty { listOfNotNull(emptyText) }
        for (entry in rows) {
            val tv = TextView(requireContext()).apply {
                text = entry
                textSize = 13f
                if (entry.startsWith("    ")) {
                    typeface = Typeface.DEFAULT
                    setTextColor(resolveSecondaryTextColor())
                } else {
                    typeface = Typeface.DEFAULT
                }
                setPadding(0, dp(3), 0, dp(3))
            }
            if (rows.size == 1 && entries.isEmpty()) {
                tv.setTextColor(resolveSecondaryTextColor())
            }
            items.addView(tv)
        }
        content.addView(section)
    }

    private fun resolveSecondaryTextColor(): Int {
        val value = android.util.TypedValue()
        requireContext().theme.resolveAttribute(android.R.attr.textColorSecondary, value, true)
        return if (value.resourceId != 0) androidx.core.content.ContextCompat.getColor(requireContext(), value.resourceId) else value.data
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun splitTokens(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun containsToken(raw: String, token: String): Boolean {
        return splitTokens(raw).contains(token)
    }
}
