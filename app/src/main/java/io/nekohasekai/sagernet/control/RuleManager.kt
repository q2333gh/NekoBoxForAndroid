package io.nekohasekai.sagernet.control

import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Owns the [nbx] managed routing rules inside the app process.
 * All reads/writes go through Room; external tools never touch sager_net.db.
 */
object RuleManager {
    const val MANAGED_PREFIX = "[nbx] "
    private const val NON_MANAGED_BASE_ORDER = 1000L

    private data class Spec(
        val name: String,
        val list: String,
        val kind: Kind,
        val outbound: Long,
        val order: Long,
    )

    private enum class Kind { DOMAIN, IP }

    private val specs = listOf(
        Spec("[nbx] whitelist-domain", "whitelist", Kind.DOMAIN, 0L, 100L),
        Spec("[nbx] whitelist-ip", "whitelist", Kind.IP, 0L, 110L),
        Spec("[nbx] blacklist-domain", "blacklist", Kind.DOMAIN, -1L, 120L),
        Spec("[nbx] blacklist-ip", "blacklist", Kind.IP, -1L, 130L),
    )

    data class Lists(
        val whitelistDomains: List<String>,
        val whitelistIps: List<String>,
        val blacklistDomains: List<String>,
        val blacklistIps: List<String>,
    )

    data class ApplyResult(
        val changed: Boolean,
        val snapshot: List<RuleEntity>,
        val whitelistCount: Int,
        val blacklistCount: Int,
    )

    private data class Entry(val kind: Kind, val norm: String)

    fun parseLists(body: JSONObject): Lists {
        val wl = body.optJSONObject("whitelist") ?: JSONObject()
        val bl = body.optJSONObject("blacklist") ?: JSONObject()
        val wlDomains = mutableSetOf<String>()
        val wlIps = mutableSetOf<String>()
        val blDomains = mutableSetOf<String>()
        val blIps = mutableSetOf<String>()

        fun consumeObject(obj: JSONObject, domains: MutableSet<String>, ips: MutableSet<String>) {
            val d = obj.optJSONArray("domains")
            val i = obj.optJSONArray("ips")
            if (d != null) {
                if (d.length() > 4096) throw ApiException(400, "invalid_rules", "domains 条目过多")
                for (idx in 0 until d.length()) {
                    val raw = d.opt(idx) as? String
                        ?: throw ApiException(400, "invalid_rules", "domains[$idx] 必须是字符串")
                    val e = normalizeEntry(raw)
                    when (e.kind) {
                        Kind.DOMAIN -> domains.add(e.norm)
                        Kind.IP -> ips.add(e.norm)
                    }
                }
            }
            if (i != null) {
                if (i.length() > 4096) throw ApiException(400, "invalid_rules", "ips 条目过多")
                for (idx in 0 until i.length()) {
                    val raw = i.opt(idx) as? String
                        ?: throw ApiException(400, "invalid_rules", "ips[$idx] 必须是字符串")
                    val e = normalizeEntry(raw)
                    when (e.kind) {
                        Kind.DOMAIN -> domains.add(e.norm)
                        Kind.IP -> ips.add(e.norm)
                    }
                }
            }
        }

        consumeObject(wl, wlDomains, wlIps)
        consumeObject(bl, blDomains, blIps)
        if (wlDomains.size + wlIps.size + blDomains.size + blIps.size > 8192) {
            throw ApiException(400, "invalid_rules", "规则总数过多")
        }
        for (e in wlDomains) if (blDomains.contains(e)) {
            throw ApiException(400, "conflict", "域名 '$e' 同时存在于 whitelist 和 blacklist")
        }
        for (e in wlIps) if (blIps.contains(e)) {
            throw ApiException(400, "conflict", "IP '$e' 同时存在于 whitelist 和 blacklist")
        }
        return Lists(
            wlDomains.sorted(),
            wlIps.sorted(),
            blDomains.sorted(),
            blIps.sorted(),
        )
    }

    private fun normalizeEntry(raw: String): Entry {
        val s = raw.trim()
        if (s.isEmpty()) throw ApiException(400, "invalid_rules", "条目不能为空")
        if (s.length > 512) throw ApiException(400, "invalid_rules", "条目过长")
        for (c in s) {
            if (c.isWhitespace() || c == ',' || c == '\n' || c == '\r') {
                throw ApiException(400, "invalid_rules", "条目不能包含空白、逗号或换行: $raw")
            }
        }
        val lower = s.lowercase(Locale.ROOT)
        if (lower.startsWith("geosite:")) {
            val token = lower.removePrefix("geosite:")
            validateRuleSetToken("geosite", token)
            return Entry(Kind.DOMAIN, "geosite:$token")
        }
        if (lower.startsWith("geoip:")) {
            val token = lower.removePrefix("geoip:")
            validateRuleSetToken("geoip", token)
            return Entry(Kind.IP, "geoip:$token")
        }
        if (lower.startsWith("full:")) {
            return Entry(Kind.DOMAIN, "full:" + normalizeHost(lower.removePrefix("full:")))
        }
        if (lower.startsWith("domain:")) {
            return Entry(Kind.DOMAIN, "domain:" + normalizeHost(lower.removePrefix("domain:")))
        }
        if (lower.startsWith("keyword:")) {
            val k = lower.removePrefix("keyword:")
            if (k.isEmpty()) throw ApiException(400, "invalid_rules", "keyword: 条目缺少关键字")
            for (c in k) {
                if (!(c.isLetterOrDigit() || c == '-' || c == '_' || c == '.' || c == '*')) {
                    throw ApiException(400, "invalid_rules", "keyword: 条目包含不支持的字符: $raw")
                }
            }
            return Entry(Kind.DOMAIN, "keyword:$k")
        }
        if (lower.startsWith("regexp:")) {
            val r = lower.removePrefix("regexp:")
            if (r.isEmpty()) throw ApiException(400, "invalid_rules", "regexp: 条目缺少表达式")
            return Entry(Kind.DOMAIN, "regexp:$r")
        }
        if (looksLikeIpOrCidr(lower)) {
            return Entry(Kind.IP, lower)
        }
        if (lower.contains(':')) {
            throw ApiException(400, "invalid_rules", "无法识别的条目: $raw")
        }
        if (lower.contains('*')) {
            throw ApiException(400, "invalid_rules", "不支持通配符 *，请使用域名后缀或 regexp:: $raw")
        }
        return Entry(Kind.DOMAIN, normalizeHost(lower))
    }

    private fun validateRuleSetToken(prefix: String, token: String) {
        if (token.isEmpty() || token.length > 128) {
            throw ApiException(400, "invalid_rules", "$prefix: 后规则集名称不合法")
        }
        for (c in token) {
            if (!(c.isLetterOrDigit() && c.code < 128 || c == '-' || c == '_' || c == '.')) {
                throw ApiException(400, "invalid_rules", "$prefix: 后规则集名称不合法")
            }
        }
    }

    private fun normalizeHost(hostIn: String): String {
        val host = hostIn.trimEnd('.')
        if (host.isEmpty() || host.length > 253) {
            throw ApiException(400, "invalid_rules", "域名不合法: $hostIn")
        }
        for (label in host.split('.')) {
            if (label.isEmpty() || label.length > 63) {
                throw ApiException(400, "invalid_rules", "域名不合法: $hostIn")
            }
            for (c in label) {
                if (!(c.isLetterOrDigit() || c == '-' || c == '_')) {
                    throw ApiException(400, "invalid_rules", "域名包含不支持的字符: $hostIn")
                }
            }
        }
        return host
    }

    private fun looksLikeIpOrCidr(s: String): Boolean {
        val slash = s.indexOf('/')
        val addr = if (slash >= 0) s.substring(0, slash) else s
        if (addr.isEmpty()) return false
        for (c in addr) {
            if (!(c in '0'..'9' || c in 'a'..'f' || c == '.' || c == ':')) return false
        }
        if (slash >= 0) {
            val prefix = s.substring(slash + 1)
            if (prefix.isEmpty() || prefix.length > 3) return false
            for (c in prefix) if (c !in '0'..'9') return false
            if (prefix.toInt() !in 0..128) return false
        }
        // 必须包含数字，避免把普通单词当成 IP
        if (!addr.any { it in '0'..'9' }) return false
        return addr.contains('.') || addr.contains(':')
    }

    private fun buildDesired(lists: Lists): Map<String, RuleEntity> {
        val desired = LinkedHashMap<String, RuleEntity>()
        for (spec in specs) {
            val entries = when (spec.name) {
                "[nbx] whitelist-domain" -> lists.whitelistDomains
                "[nbx] whitelist-ip" -> lists.whitelistIps
                "[nbx] blacklist-domain" -> lists.blacklistDomains
                "[nbx] blacklist-ip" -> lists.blacklistIps
                else -> emptyList()
            }
            if (entries.isEmpty()) continue
            val joined = entries.joinToString("\n")
            desired[spec.name] = RuleEntity(
                id = 0L,
                name = spec.name,
                config = "",
                userOrder = spec.order,
                enabled = true,
                domains = if (spec.kind == Kind.DOMAIN) joined else "",
                ip = if (spec.kind == Kind.IP) joined else "",
                port = "",
                sourcePort = "",
                network = "",
                source = "",
                protocol = "",
                outbound = spec.outbound,
                packages = emptySet(),
            )
        }
        return desired
    }

    /**
     * Compute final rule table, diff with current DB, write in a Room transaction.
     * Returns a snapshot of the old rules for rollback if a later core reload fails.
     */
    fun apply(lists: Lists): ApplyResult {
        val dao = SagerDatabase.rulesDao
        val old = dao.allRules().map { it.copy(packages = it.packages.toSet()) }
        val desired = buildDesired(lists)
        val managedOld = old.filter { it.name.startsWith(MANAGED_PREFIX) }
        val nonManaged = old.filter { !it.name.startsWith(MANAGED_PREFIX) }

        val finalRules = ArrayList<RuleEntity>(old.size + 4)
        if (desired.isNotEmpty()) {
            nonManaged.forEachIndexed { index, rule ->
                finalRules.add(rule.copy(userOrder = NON_MANAGED_BASE_ORDER + index.toLong() * 10L))
            }
        } else {
            finalRules.addAll(nonManaged)
        }
        val firstManagedByName = LinkedHashMap<String, RuleEntity>()
        for (r in managedOld.sortedBy { it.id }) {
            if (!firstManagedByName.containsKey(r.name)) firstManagedByName[r.name] = r
        }
        // Fixed spec order, only create rules with non-empty entries.
        for (spec in specs) {
            val template = desired[spec.name] ?: continue
            val existing = firstManagedByName[spec.name]
            finalRules.add(
                if (existing != null) template.copy(id = existing.id) else template
            )
        }

        val oldById = old.associateBy { it.id }
        val finalById = finalRules.filter { it.id != 0L }.associateBy { it.id }
        var changed = finalRules.any { it.id == 0L }
        if (!changed) {
            if (finalById.size != oldById.size) {
                changed = true
            } else {
                for ((id, oldRule) in oldById) {
                    val newRule = finalById[id]
                    if (newRule == null || newRule != oldRule) {
                        changed = true
                        break
                    }
                }
            }
        }

        if (changed) {
            SagerDatabase.instance.runInTransaction {
                val current = dao.allRules()
                for (r in current) {
                    val f = finalById[r.id]
                    if (f == null) {
                        dao.deleteById(r.id)
                    } else if (f != r) {
                        dao.updateRule(f)
                    }
                }
                for (f in finalRules) {
                    if (f.id == 0L) {
                        val copied = f.copy()
                        val newId = dao.createRule(copied)
                        copied.id = newId
                    }
                }
            }
        }
        val wlCount = lists.whitelistDomains.size + lists.whitelistIps.size
        val blCount = lists.blacklistDomains.size + lists.blacklistIps.size
        return ApplyResult(changed, old, wlCount, blCount)
    }

    /** Restore an old rules snapshot (used when core reload fails after DB write). */
    fun restore(snapshot: List<RuleEntity>) {
        val dao = SagerDatabase.rulesDao
        SagerDatabase.instance.runInTransaction {
            val current = dao.allRules()
            val snapById = snapshot.associateBy { it.id }
            for (r in current) {
                if (!snapById.containsKey(r.id)) {
                    dao.deleteById(r.id)
                }
            }
            val currentById = current.associateBy { it.id }
            for (s in snapshot) {
                val c = currentById[s.id]
                if (c != null) {
                    if (c != s) dao.updateRule(s.copy())
                } else {
                    dao.createRule(s.copy(id = 0L))
                }
            }
        }
    }

    fun managedRulesJson(): JSONArray {
        val arr = JSONArray()
        for (r in SagerDatabase.rulesDao.allRules()) {
            if (!r.name.startsWith(MANAGED_PREFIX)) continue
            val entry = JSONObject()
            entry.put("id", r.id)
            entry.put("name", r.name)
            entry.put("order", r.userOrder)
            entry.put("outbound", r.outbound)
            entry.put("enabled", r.enabled)
            val domains = JSONArray()
            if (r.domains.isNotEmpty()) {
                for (d in r.domains.split('\n')) if (d.isNotEmpty()) domains.put(d)
            }
            val ips = JSONArray()
            if (r.ip.isNotEmpty()) {
                for (i in r.ip.split('\n')) if (i.isNotEmpty()) ips.put(i)
            }
            entry.put("domains", domains)
            entry.put("ips", ips)
            arr.put(entry)
        }
        return arr
    }

    fun managedCounts(): Pair<Int, Int> {
        var wl = 0
        var bl = 0
        for (r in SagerDatabase.rulesDao.allRules()) {
            if (!r.name.startsWith(MANAGED_PREFIX) || !r.enabled) continue
            val n = (r.domains.takeIf { it.isNotBlank() }?.split('\n')?.count { it.isNotBlank() } ?: 0) +
                (r.ip.takeIf { it.isNotBlank() }?.split('\n')?.count { it.isNotBlank() } ?: 0)
            if (r.name.contains("whitelist")) wl += n else if (r.name.contains("blacklist")) bl += n
        }
        return wl to bl
    }
}
