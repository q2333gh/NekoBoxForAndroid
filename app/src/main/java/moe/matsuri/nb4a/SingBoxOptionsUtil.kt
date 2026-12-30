package moe.matsuri.nb4a

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.isIpAddress
import moe.matsuri.nb4a.SingBoxOptions.DNSServerOptions
import moe.matsuri.nb4a.SingBoxOptions.RuleSet

object SingBoxOptionsUtil {

    fun domainStrategy(tag: String): String {
        fun auto2(key: String, newS: String): String {
            return (DataStore.configurationStore.getString(key) ?: "").replace("auto", newS)
        }
        return when (tag) {
            "dns-remote" -> {
                auto2("domain_strategy_for_remote", "")
            }

            "dns-direct" -> {
                auto2("domain_strategy_for_direct", "")
            }

            // server
            else -> {
                auto2("domain_strategy_for_server", "prefer_ipv4")
            }
        }
    }

    /**
     * Build typed DNS server options for sing-box 1.12+.
     * Legacy `address` formats were removed in 1.14.
     * @see <a href="https://sing-box.sagernet.org/migration/#migrate-to-new-dns-server-formats">Migration</a>
     */
    fun buildDNSServer(
        raw: String,
        tag: String? = null,
        detour: String? = null,
        domainResolver: String? = null,
    ): DNSServerOptions {
        val options = DNSServerOptions()
        options.tag = tag
        options.detour = detour
        options.domain_resolver = domainResolver

        val trimmed = raw.trim()
        when {
            trimmed == "local" || trimmed == "local://" -> {
                options.type = "local"
            }

            trimmed == "fakeip" || trimmed.startsWith("fakeip://") -> {
                options.type = "fakeip"
            }

            trimmed.startsWith("dhcp://") -> {
                options.type = "dhcp"
                val iface = trimmed.removePrefix("dhcp://").takeIf { it.isNotBlank() && it != "auto" }
                if (iface != null) options._hack_config_map["interface"] = iface
            }

            else -> {
                val scheme: String
                val rest: String
                if (trimmed.contains("://")) {
                    scheme = trimmed.substringBefore("://").lowercase()
                    rest = trimmed.substringAfter("://")
                } else if (trimmed.isIpAddress()) {
                    scheme = "udp"
                    rest = trimmed
                } else {
                    // plain host like dns.google → DoH (NekoBox default style)
                    scheme = "https"
                    rest = trimmed
                }

                options.type = when (scheme) {
                    "h3", "http3" -> "h3"
                    else -> scheme
                }

                val hostPort: String
                val path: String?
                if (options.type == "https" || options.type == "h3") {
                    val slash = rest.indexOf('/')
                    if (slash >= 0) {
                        hostPort = rest.substring(0, slash)
                        path = rest.substring(slash).ifBlank { null }
                    } else {
                        hostPort = rest
                        path = null
                    }
                    if (!path.isNullOrBlank() && path != "/") options.path = path
                } else {
                    hostPort = rest.substringBefore('/')
                }

                val host: String
                val port: Int?
                if (hostPort.startsWith("[")) {
                    val end = hostPort.indexOf(']')
                    host = if (end > 0) hostPort.substring(1, end) else hostPort
                    port = hostPort.substringAfter("]:", "").toIntOrNull()
                } else {
                    val colon = hostPort.lastIndexOf(':')
                    if (colon > 0 && hostPort.indexOf(':') == colon) {
                        host = hostPort.substring(0, colon)
                        port = hostPort.substring(colon + 1).toIntOrNull()
                    } else {
                        host = hostPort
                        port = null
                    }
                }
                if (host.isBlank()) throw IllegalArgumentException("Invalid DNS server: $raw")
                options.server = host
                if (port != null) options.server_port = port
            }
        }
        return options
    }

}

fun SingBoxOptions.DNSRule_DefaultOptions.makeSingBoxRule(list: List<String>) {
    rule_set = mutableListOf<String>()
    domain = mutableListOf<String>()
    domain_suffix = mutableListOf<String>()
    domain_regex = mutableListOf<String>()
    domain_keyword = mutableListOf<String>()
    list.forEach {
        if (it.startsWith("geosite:")) {
            rule_set.plusAssign(it)
        } else if (it.startsWith("full:")) {
            domain.plusAssign(it.removePrefix("full:").lowercase())
        } else if (it.startsWith("domain:")) {
            domain_suffix.plusAssign(it.removePrefix("domain:").lowercase())
        } else if (it.startsWith("regexp:")) {
            domain_regex.plusAssign(it.removePrefix("regexp:").lowercase())
        } else if (it.startsWith("keyword:")) {
            domain_keyword.plusAssign(it.removePrefix("keyword:").lowercase())
        } else {
            domain_suffix.plusAssign(it.lowercase())
        }
    }
    rule_set?.removeIf { it.isNullOrBlank() }
    domain?.removeIf { it.isNullOrBlank() }
    domain_suffix?.removeIf { it.isNullOrBlank() }
    domain_regex?.removeIf { it.isNullOrBlank() }
    domain_keyword?.removeIf { it.isNullOrBlank() }
    if (rule_set?.isEmpty() == true) rule_set = null
    if (domain?.isEmpty() == true) domain = null
    if (domain_suffix?.isEmpty() == true) domain_suffix = null
    if (domain_regex?.isEmpty() == true) domain_regex = null
    if (domain_keyword?.isEmpty() == true) domain_keyword = null
}

fun SingBoxOptions.DNSRule_DefaultOptions.checkEmpty(): Boolean {
    if (rule_set?.isNotEmpty() == true) return false
    if (domain?.isNotEmpty() == true) return false
    if (domain_suffix?.isNotEmpty() == true) return false
    if (domain_regex?.isNotEmpty() == true) return false
    if (domain_keyword?.isNotEmpty() == true) return false
    if (user_id?.isNotEmpty() == true) return false
    if (!action.isNullOrBlank()) return false
    return true
}

fun generateRuleSet(ruleSetString: List<String>, ruleSet: MutableList<RuleSet>) {
    ruleSetString.forEach {
        when {
            it.startsWith("geoip:") -> {
                ruleSet.add(RuleSet().apply {
                    type = "local"
                    tag = it
                    format = "binary"
                    path = it
                })
            }

            it.startsWith("geosite:") -> {
                ruleSet.add(RuleSet().apply {
                    type = "local"
                    tag = it
                    format = "binary"
                    path = it
                })
            }
        }
    }
}

fun SingBoxOptions.Rule_DefaultOptions.makeSingBoxRule(list: List<String>, isIP: Boolean) {
    if (isIP) {
        ip_cidr = mutableListOf<String>()
        rule_set = mutableListOf<String>()
    } else {
        rule_set = mutableListOf<String>()
        domain = mutableListOf<String>()
        domain_suffix = mutableListOf<String>()
        domain_regex = mutableListOf<String>()
        domain_keyword = mutableListOf<String>()
    }
    list.forEach {
        if (isIP) {
            if (it.startsWith("geoip:")) {
                if (it == "geoip:private") {
                    ip_is_private = true
                } else {
                    rule_set.plusAssign(it)
                }
            } else {
                ip_cidr.plusAssign(it)
            }
            return@forEach
        }
        if (it.startsWith("geosite:")) {
            rule_set.plusAssign(it)
        } else if (it.startsWith("full:")) {
            domain.plusAssign(it.removePrefix("full:").lowercase())
        } else if (it.startsWith("domain:")) {
            domain_suffix.plusAssign(it.removePrefix("domain:").lowercase())
        } else if (it.startsWith("regexp:")) {
            domain_regex.plusAssign(it.removePrefix("regexp:").lowercase())
        } else if (it.startsWith("keyword:")) {
            domain_keyword.plusAssign(it.removePrefix("keyword:").lowercase())
        } else {
            domain_suffix.plusAssign(it.lowercase())
        }
    }
    ip_cidr?.removeIf { it.isNullOrBlank() }
    rule_set?.removeIf { it.isNullOrBlank() }
    domain?.removeIf { it.isNullOrBlank() }
    domain_suffix?.removeIf { it.isNullOrBlank() }
    domain_regex?.removeIf { it.isNullOrBlank() }
    domain_keyword?.removeIf { it.isNullOrBlank() }
    if (ip_cidr?.isEmpty() == true) ip_cidr = null
    if (domain?.isEmpty() == true) domain = null
    if (domain_suffix?.isEmpty() == true) domain_suffix = null
    if (domain_regex?.isEmpty() == true) domain_regex = null
    if (domain_keyword?.isEmpty() == true) domain_keyword = null
}

fun SingBoxOptions.Rule_DefaultOptions.checkEmpty(): Boolean {
    if (ip_cidr?.isNotEmpty() == true) return false
    if (domain?.isNotEmpty() == true) return false
    if (rule_set?.isNotEmpty() == true) return false
    if (domain_suffix?.isNotEmpty() == true) return false
    if (domain_regex?.isNotEmpty() == true) return false
    if (domain_keyword?.isNotEmpty() == true) return false
    if (user_id?.isNotEmpty() == true) return false
    //
    if (port?.isNotEmpty() == true) return false
    if (port_range?.isNotEmpty() == true) return false
    if (source_ip_cidr?.isNotEmpty() == true) return false
    //
    if (!_hack_custom_config.isNullOrBlank()) return false
    return true
}
