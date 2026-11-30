package io.nekohasekai.sagernet.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import java.io.IOException
import java.sql.SQLException
import java.util.*


object ProfileManager {

    interface Listener {
        suspend fun onAdd(profile: ProxyEntity)
        suspend fun onUpdated(data: TrafficData)
        suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean)
        suspend fun onRemoved(groupId: Long, profileId: Long)
    }

    interface RuleListener {
        suspend fun onAdd(rule: RuleEntity)
        suspend fun onUpdated(rule: RuleEntity)
        suspend fun onRemoved(ruleId: Long)
        suspend fun onCleared()
    }

    private val listeners = ArrayList<Listener>()
    private val ruleListeners = ArrayList<RuleListener>()

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            what(listener)
        }
    }

    suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) {
        val ruleListeners = synchronized(ruleListeners) {
            ruleListeners.toList()
        }
        for (listener in ruleListeners) {
            what(listener)
        }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    fun addListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.add(listener)
        }
    }

    fun removeListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.remove(listener)
        }
    }

    suspend fun createProfile(groupId: Long, bean: AbstractBean): ProxyEntity {
        bean.applyDefaultValues()

        val profile = ProxyEntity(groupId = groupId).apply {
            id = 0
            putBean(bean)
            userOrder = SagerDatabase.proxyDao.nextOrder(groupId) ?: 1
        }
        profile.id = SagerDatabase.proxyDao.addProxy(profile)
        iterator { onAdd(profile) }
        return profile
    }

    suspend fun updateProfile(profile: ProxyEntity) {
        SagerDatabase.proxyDao.updateProxy(profile)
        iterator { onUpdated(profile, false) }
    }

    suspend fun updateProfile(profiles: List<ProxyEntity>) {
        SagerDatabase.proxyDao.updateProxy(profiles)
        profiles.forEach {
            iterator { onUpdated(it, false) }
        }
    }

    suspend fun deleteProfile2(groupId: Long, profileId: Long) {
        if (SagerDatabase.proxyDao.deleteById(profileId) == 0) return
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
    }

    suspend fun deleteProfile(groupId: Long, profileId: Long) {
        if (SagerDatabase.proxyDao.deleteById(profileId) == 0) return
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        iterator { onRemoved(groupId, profileId) }
        if (SagerDatabase.proxyDao.countByGroup(groupId) > 1) {
            GroupManager.rearrange(groupId)
        }
    }

    fun getProfile(profileId: Long): ProxyEntity? {
        if (profileId == 0L) return null
        return try {
            SagerDatabase.proxyDao.getById(profileId)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            null
        }
    }

    fun getProfiles(profileIds: List<Long>): List<ProxyEntity> {
        if (profileIds.isEmpty()) return listOf()
        return try {
            SagerDatabase.proxyDao.getEntities(profileIds)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            listOf()
        }
    }

    // postUpdate: post to listeners, don't change the DB

    suspend fun postUpdate(profileId: Long, noTraffic: Boolean = false) {
        postUpdate(getProfile(profileId) ?: return, noTraffic)
    }

    suspend fun postUpdate(profile: ProxyEntity, noTraffic: Boolean = false) {
        iterator { onUpdated(profile, noTraffic) }
    }

    suspend fun postUpdate(data: TrafficData) {
        iterator { onUpdated(data) }
    }

    suspend fun createRule(rule: RuleEntity, post: Boolean = true): RuleEntity {
        rule.userOrder = SagerDatabase.rulesDao.nextOrder() ?: 1
        rule.id = SagerDatabase.rulesDao.createRule(rule)
        if (post) {
            ruleIterator { onAdd(rule) }
        }
        return rule
    }

    suspend fun updateRule(rule: RuleEntity, post: Boolean = true) {
        SagerDatabase.rulesDao.updateRule(rule)
        if (post) {
            ruleIterator { onUpdated(rule) }
        }
    }

    suspend fun deleteRule(ruleId: Long) {
        if (SagerDatabase.rulesDao.deleteById(ruleId) == 0) return
        ruleIterator { onRemoved(ruleId) }
    }

    suspend fun deleteRules(rules: List<RuleEntity>) {
        SagerDatabase.rulesDao.deleteRules(rules)
        ruleIterator {
            rules.forEach { onRemoved(it.id) }
        }
    }

    suspend fun getRules(): List<RuleEntity> {
        ensureDefaultRouteRules()
        return SagerDatabase.rulesDao.allRules()
    }

    /**
     * Ensure built-in route rules exist and CN split rules match [DataStore.autoSplitChina].
     *
     * Default policy (autoSplitChina=true):
     * - geosite:cn / geoip:cn → direct (bypass), enabled
     * - everything else → proxy (route.final)
     *
     * All system seed/sync writes are silent (post=false) so they never spam
     * "need reload" snackbars or break a fresh install UX.
     */
    suspend fun ensureDefaultRouteRules() {
        var rules = SagerDatabase.rulesDao.allRules()
        if (rules.isEmpty() && !DataStore.rulesFirstCreate) {
            DataStore.rulesFirstCreate = true
            seedBuiltInRules()
            rules = SagerDatabase.rulesDao.allRules()
        }

        // One-shot migration: older builds seeded CN rules as enabled=false.
        if (!DataStore.chinaSplitMigrated) {
            DataStore.chinaSplitMigrated = true
            var changed = false
            for (rule in rules) {
                if (!isChinaSplitRule(rule)) continue
                if (DataStore.autoSplitChina && (!rule.enabled || rule.outbound != -1L)) {
                    rule.enabled = true
                    rule.outbound = -1L
                    SagerDatabase.rulesDao.updateRule(rule)
                    changed = true
                }
            }
            // Keep optional QUIC block off by default (can break some sites).
            for (rule in rules) {
                val isQuic = rule.network == "udp" && rule.port == "443" && rule.outbound == -2L
                if (isQuic && rule.enabled) {
                    rule.enabled = false
                    SagerDatabase.rulesDao.updateRule(rule)
                    changed = true
                }
            }
            if (changed) {
                Logs.w("Migrated: CN split enabled; optional QUIC left off by default")
            }
        }

        // One-shot: turn on Block ADs (geosite:category-ads-all → block).
        if (!DataStore.adsBlockMigrated) {
            DataStore.adsBlockMigrated = true
            ensureAdsBlockRule(enabled = true, notifyUi = false)
        }

        syncChinaSplitRules(DataStore.autoSplitChina, notifyUi = false)
    }

    /** Ensure ads-block rule exists and matches [enabled]. */
    private suspend fun ensureAdsBlockRule(enabled: Boolean, notifyUi: Boolean) {
        val rules = SagerDatabase.rulesDao.allRules()
        var found = false
        for (rule in rules) {
            if (!rule.domains.contains("geosite:category-ads-all")) continue
            found = true
            if (rule.enabled != enabled || rule.outbound != -2L) {
                rule.enabled = enabled
                rule.outbound = -2L
                updateRule(rule, post = notifyUi)
            }
        }
        if (!found) {
            createRule(
                RuleEntity(
                    name = app.getString(R.string.route_opt_block_ads),
                    domains = "geosite:category-ads-all",
                    outbound = -2,
                    enabled = enabled,
                ),
                post = notifyUi,
            )
        }
    }

    /**
     * Enable/disable CN domain+IP bypass rules.
     * @param notifyUi when false (system path), do not notify RuleListeners → no needReload snackbar.
     */
    suspend fun syncChinaSplitRules(enabled: Boolean, notifyUi: Boolean = true) {
        val rules = SagerDatabase.rulesDao.allRules()
        var hasGeosite = false
        var hasGeoip = false
        for (rule in rules) {
            val isGeosite = ruleHasToken(rule.domains, "geosite:cn")
            val isGeoip = ruleHasToken(rule.ip, "geoip:cn")
            if (!isGeosite && !isGeoip) continue
            if (isGeosite) hasGeosite = true
            if (isGeoip) hasGeoip = true
            if (rule.enabled != enabled || rule.outbound != -1L) {
                rule.enabled = enabled
                rule.outbound = -1L
                updateRule(rule, post = notifyUi)
            }
        }
        if (enabled) {
            if (!hasGeosite) {
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_bypass_domain, "中国"),
                        domains = "geosite:cn",
                        outbound = -1,
                        enabled = true,
                    ),
                    post = notifyUi,
                )
            }
            if (!hasGeoip) {
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_bypass_ip, "中国"),
                        ip = "geoip:cn",
                        outbound = -1,
                        enabled = true,
                    ),
                    post = notifyUi,
                )
            }
        }
    }

    private fun isChinaSplitRule(rule: RuleEntity): Boolean {
        return ruleHasToken(rule.domains, "geosite:cn") || ruleHasToken(rule.ip, "geoip:cn")
    }

    private fun ruleHasToken(field: String, token: String): Boolean {
        if (field.isBlank()) return false
        if (field.trim() == token) return true
        return field.split('\n', ',', ' ', '\t').any { it.trim() == token }
    }

    private suspend fun seedBuiltInRules() {
        // QUIC block stays optional/off — can break some sites.
        createRule(
            RuleEntity(
                name = app.getString(R.string.route_opt_block_quic),
                port = "443",
                network = "udp",
                outbound = -2,
                enabled = false,
            ),
            post = false,
        )
        // Ads block ON by default (geosite category → block outbound).
        createRule(
            RuleEntity(
                name = app.getString(R.string.route_opt_block_ads),
                domains = "geosite:category-ads-all",
                outbound = -2,
                enabled = true,
            ),
            post = false,
        )

        // Always seed China split ON for Chinese locale installs; also for others as cn.
        val countries = mutableListOf("cn:中国")
        if (Locale.getDefault().country != Locale.CHINA.country) {
            countries += "ir:Iran"
            countries += "ru:Russia"
        }
        for (c in countries) {
            val country = c.substringBefore(":")
            val displayCountry = c.substringAfter(":")
            if (country == "cn") {
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_play_store, displayCountry),
                        domains = "googleapis.cn",
                        outbound = 0,
                        enabled = true,
                    ),
                    post = false,
                )
            }
            // Domestic domains / IPs → direct; foreign → proxy (route.final).
            // Only CN is ON by default (autoSplitChina). Other country templates stay off.
            val enabled = country == "cn" && DataStore.autoSplitChina
            createRule(
                RuleEntity(
                    name = app.getString(R.string.route_bypass_domain, displayCountry),
                    domains = "geosite:$country",
                    outbound = -1,
                    enabled = enabled,
                ),
                post = false,
            )
            createRule(
                RuleEntity(
                    name = app.getString(R.string.route_bypass_ip, displayCountry),
                    ip = "geoip:$country",
                    outbound = -1,
                    enabled = enabled,
                ),
                post = false,
            )
        }
    }

}
