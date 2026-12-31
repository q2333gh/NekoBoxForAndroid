package io.nekohasekai.sagernet.control

import android.os.SystemClock
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.CoreReloadException
import io.nekohasekai.sagernet.bg.proto.TestInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.runBlocking
import libcore.Libcore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class ApiException(val status: Int, val code: String, override val message: String) : Exception(message)

object ControlBridge {
    const val API_VERSION = 1
    private val operationLock = Any()

    fun dispatch(method: String, path: String, body: ByteArray): Any {
        return when (path) {
            "/v1/status" -> {
                requireMethod(method, "GET")
                status()
            }
            "/v1/rules" -> {
                requireMethod(method, "GET")
                rules()
            }
            "/v1/rules/effective" -> {
                requireMethod(method, "GET")
                effectiveRules()
            }
            "/v1/rules/apply" -> {
                requireMethod(method, "POST")
                applyRules(parseJsonObject(body))
            }
            "/v1/core/reload" -> {
                requireMethod(method, "POST")
                reloadCore(parseJsonObject(body))
            }
            "/v1/profiles" -> {
                requireMethod(method, "GET")
                profiles()
            }
            "/v1/profiles/test" -> {
                requireMethod(method, "POST")
                testProfiles(parseJsonObject(body))
            }
            else -> throw ApiException(404, "not_found", "unknown endpoint: $path")
        }
    }

    private fun requireMethod(actual: String, expected: String) {
        if (actual != expected) throw ApiException(405, "method_not_allowed", "expected $expected")
    }

    private fun parseJsonObject(body: ByteArray): JSONObject {
        if (body.isEmpty()) return JSONObject()
        return try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Throwable) {
            throw ApiException(400, "invalid_json", "request body is not valid JSON")
        }
    }

    private fun status(): JSONObject {
        val out = JSONObject()
        out.put("api_version", API_VERSION)
        out.put("app_version", BuildConfig.VERSION_NAME)
        out.put("app_version_code", BuildConfig.VERSION_CODE)
        out.put("core_version", runCatching { Libcore.versionBox() }.getOrDefault(""))
        val state = DataStore.serviceState
        out.put("service_state", state.name)
        val vpn = DataStore.vpnService
        out.put("vpn_service", vpn != null)
        out.put("tun_up", vpn?.conn != null)
        val coreRunning = runCatching {
            DataStore.baseService?.data?.proxy?.isInitialized() == true
        }.getOrDefault(false)
        out.put("core_running", coreRunning)
        out.put("selected_profile_id", DataStore.selectedProxy)
        out.put("current_profile_id", DataStore.currentProfile)
        val (wl, bl) = RuleManager.managedCounts()
        out.put("whitelist_count", wl)
        out.put("blacklist_count", bl)
        return out
    }

    private fun rules(): JSONObject {
        val managed = RuleManager.managedRulesJson()
        val all = JSONArray()
        for (r in SagerDatabase.rulesDao.allRules()) {
            val item = JSONObject()
            item.put("id", r.id)
            item.put("name", r.name)
            item.put("order", r.userOrder)
            item.put("outbound", r.outbound)
            item.put("enabled", r.enabled)
            item.put("domains", r.domains)
            item.put("ip", r.ip)
            item.put("port", r.port)
            item.put("network", r.network)
            item.put("protocol", r.protocol)
            item.put("packages", r.packages.size)
            all.put(item)
        }
        return JSONObject()
            .put("managed", managed)
            .put("all", all)
    }

    private fun effectiveRules(): JSONObject {
        val box = try {
            DataStore.baseService?.data?.proxy?.box
        } catch (_: Throwable) {
            null
        } ?: throw ApiException(409, "not_connected", "NekoBox core is not running")
        val raw = try {
            box.routeRules()
        } catch (e: Throwable) {
            throw ApiException(500, "core_error", e.message ?: e.javaClass.simpleName)
        }
        val parsed = try {
            JSONObject(raw)
        } catch (e: Throwable) {
            throw ApiException(500, "core_parse_error", e.message ?: e.javaClass.simpleName)
        }
        val rules = parsed.optJSONArray("rules") ?: JSONArray()
        return JSONObject()
            .put("source", "core_router")
            .put("count", rules.length())
            .put("rules", rules)
    }

    private fun applyRules(body: JSONObject): JSONObject {
        val lists = RuleManager.parseLists(body)
        synchronized(operationLock) {
            val result = RuleManager.apply(lists)
            val out = JSONObject()
            out.put("changed", result.changed)
            out.put("whitelist_count", result.whitelistCount)
            out.put("blacklist_count", result.blacklistCount)
            if (!result.changed) {
                out.put("reloaded", false)
                return out
            }
            val vpn = DataStore.vpnService
            if (DataStore.serviceState != BaseService.State.Connected || vpn == null) {
                out.put("reloaded", false)
                out.put("note", "VPN not connected; rules persisted for next connect")
                return out
            }
            val started = SystemClock.elapsedRealtime()
            try {
                val coreMs = runBlocking { vpn.reloadCoreConfig() }
                out.put("reloaded", true)
                out.put("core_reload_ms", coreMs)
                out.put("total_ms", SystemClock.elapsedRealtime() - started)
                return out
            } catch (e: Throwable) {
                // Roll back managed rules, then bring core back with old rules if it was torn down.
                RuleManager.restore(result.snapshot)
                val restoreOutcome = restoreCoreAfterFailure(vpn, e)
                throw ApiException(
                    500,
                    "reload_failed",
                    "内核重载失败，规则已回滚: ${e.message}; $restoreOutcome",
                )
            }
        }
    }

    private fun reloadCore(@Suppress("UNUSED_PARAMETER") body: JSONObject): JSONObject {
        synchronized(operationLock) {
            val vpn = DataStore.vpnService
            if (DataStore.serviceState != BaseService.State.Connected || vpn == null) {
                throw ApiException(409, "not_connected", "NekoBox VPN is not connected")
            }
            val started = SystemClock.elapsedRealtime()
            try {
                val coreMs = runBlocking { vpn.reloadCoreConfig() }
                return JSONObject()
                    .put("reloaded", true)
                    .put("core_reload_ms", coreMs)
                    .put("total_ms", SystemClock.elapsedRealtime() - started)
            } catch (e: Throwable) {
                val restoreOutcome = restoreCoreAfterFailure(vpn, e)
                throw ApiException(
                    500,
                    "reload_failed",
                    "内核重载失败: ${e.message}; $restoreOutcome",
                )
            }
        }
    }

    private fun restoreCoreAfterFailure(
        vpn: io.nekohasekai.sagernet.bg.VpnService,
        error: Throwable,
    ): String {
        if (error is CoreReloadException && !error.needsRestore) {
            return "旧内核未受影响"
        }
        return try {
            runBlocking { vpn.reloadCoreConfig() }
            "已用当前 DB 重新启动内核"
        } catch (re: Throwable) {
            "恢复内核失败: ${re.message}"
        }
    }

    private fun profiles(): JSONObject {
        val groups = JSONArray()
        for (g in SagerDatabase.groupDao.allGroups()) {
            val item = JSONObject()
            item.put("id", g.id)
            item.put("name", runCatching { g.displayName() }.getOrElse { "group-${g.id}" })
            item.put("type", g.type)
            item.put("ungrouped", g.ungrouped)
            item.put("selector", g.isSelector)
            groups.put(item)
        }
        val entities = SagerDatabase.proxyDao.getAll()
            .sortedWith(compareBy<ProxyEntity>({ it.groupId }, { it.userOrder }, { it.id }))
        val profiles = JSONArray()
        for (e in entities) {
            val item = JSONObject()
            item.put("id", e.id)
            item.put("group_id", e.groupId)
            item.put("name", runCatching { e.displayName() }.getOrElse { "profile-${e.id}" })
            item.put("type", e.type)
            item.put("status", e.status)
            item.put("ping", e.ping)
            item.put("selected", e.id == DataStore.selectedProxy)
            item.put("active", e.id == DataStore.currentProfile)
            val error = e.error
            item.put("error", if (error.isNullOrBlank()) JSONObject.NULL else error)
            profiles.put(item)
        }
        return JSONObject()
            .put("groups", groups)
            .put("profiles", profiles)
            .put("selected_profile_id", DataStore.selectedProxy)
            .put("current_profile_id", DataStore.currentProfile)
    }

    private fun testProfiles(body: JSONObject): JSONObject {
        val url = body.optString("url", "").takeIf { it.isNotBlank() } ?: DataStore.connectionTestURL
        val timeoutMs = body.optInt("timeout_ms", 5000).coerceIn(500, 30000)
        val concurrency = body.optInt("concurrency", 4).coerceIn(1, 8)
        val ids = body.optJSONArray("ids")
        val groupId = if (body.has("group_id") && !body.isNull("group_id")) {
            body.optLong("group_id")
        } else {
            null
        }
        val testAll = body.optBoolean("all", false)

        val dao = SagerDatabase.proxyDao
        val entities: List<ProxyEntity> = when {
            ids != null && ids.length() > 0 -> {
                val list = ArrayList<ProxyEntity>(ids.length())
                for (i in 0 until ids.length()) {
                    val id = ids.optLong(i, -1L)
                    if (id <= 0L) continue
                    dao.getById(id)?.let { list.add(it) }
                    if (list.size >= 256) break
                }
                list
            }
            testAll -> dao.getAll().take(256)
            groupId != null -> dao.getByGroup(groupId).take(256)
            else -> {
                val selected = dao.getById(DataStore.selectedProxy)
                if (selected != null) dao.getByGroup(selected.groupId).take(256) else dao.getAll().take(256)
            }
        }

        val started = SystemClock.elapsedRealtime()
        val results = JSONArray()
        if (entities.isEmpty()) {
            return JSONObject()
                .put("url", url)
                .put("timeout_ms", timeoutMs)
                .put("concurrency", concurrency)
                .put("count", 0)
                .put("results", results)
                .put("elapsed_ms", 0L)
        }

        val threadNo = AtomicInteger(0)
        val factory = ThreadFactory { r ->
            Thread(r, "nbx-test-${threadNo.incrementAndGet()}").apply { isDaemon = true }
        }
        val workers = minOf(concurrency, entities.size)
        val pool = ThreadPoolExecutor(
            workers, workers, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(), factory
        )
        try {
            val futures = entities.map { entity ->
                pool.submit<JSONObject> {
                    val item = JSONObject()
                    item.put("id", entity.id)
                    item.put("group_id", entity.groupId)
                    item.put("name", runCatching { entity.displayName() }.getOrElse { "profile-${entity.id}" })
                    val testStart = SystemClock.elapsedRealtime()
                    try {
                        val latency = runBlocking { TestInstance(entity, url, timeoutMs).doTest() }
                        item.put("alive", latency >= 0)
                        item.put("latency_ms", latency)
                        item.put("elapsed_ms", SystemClock.elapsedRealtime() - testStart)
                        item.put("error", JSONObject.NULL)
                    } catch (e: Throwable) {
                        item.put("alive", false)
                        item.put("latency_ms", JSONObject.NULL)
                        item.put("elapsed_ms", SystemClock.elapsedRealtime() - testStart)
                        item.put("error", e.readableMessage ?: e.message ?: e.javaClass.simpleName)
                    }
                    item
                }
            }
            val perTaskWait = (timeoutMs + 12000).toLong()
            for (f in futures) {
                try {
                    results.put(f.get(perTaskWait, TimeUnit.MILLISECONDS))
                } catch (e: TimeoutException) {
                    f.cancel(true)
                    results.put(JSONObject().put("alive", false).put("error", "client wait timeout"))
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return JSONObject()
            .put("url", url)
            .put("timeout_ms", timeoutMs)
            .put("concurrency", concurrency)
            .put("count", results.length())
            .put("results", results)
            .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
    }
}
