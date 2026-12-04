package com.kingzcheung.xime.cloud

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

data class CloudCallLogEntry(
    val timestampMs: Long,
    val op: String,
    val mode: String,
    val pinyin: String = "",
    val preedit: String = "",
    val context: String = "",
    val localCandidates: List<String> = emptyList(),
    val ok: Boolean = false,
    val best: String = "",
    val generated: List<String> = emptyList(),
    val reranked: List<String> = emptyList(),
    val roundTripMs: Long = 0L,
    val serverElapsedMs: Long = 0L,
    val error: String = "",
)

data class CloudNetworkStatsSnapshot(
    val totalRequests: Long = 0L,
    val inferSuccess: Long = 0L,
    val inferFailed: Long = 0L,
    val warmupRequests: Long = 0L,
    val avgLatencyMs: Long = 0L,
    val p95LatencyMs: Long = 0L,
    val p99LatencyMs: Long = 0L,
    val avgServerMs: Long = 0L,
    val sampleCount: Int = 0,
    val lastError: String = "",
    val recentLogs: List<CloudCallLogEntry> = emptyList(),
)

/**
 * 纯逻辑统计累加器（无 Android 依赖，便于纯 JVM 单元测试）：
 * - 总请求数、成功/失败/预热计数与累计均值覆盖全部历史请求；
 * - P95 / P99 基于最近 [MAX_SAMPLES] 条成功推理端到端耗时（RTT）样本使用 nearest-rank 精确计算；
 * - 保留最近 [MAX_RECENT_LOGS] 条（10 条）完整调用与返回记录（最新在前）。
 */
internal class CloudStatsAccumulator(
    private val maxSamples: Int = MAX_SAMPLES,
    private val maxRecentLogs: Int = MAX_RECENT_LOGS,
) {
    private var inferSuccess: Long = 0L
    private var inferFailed: Long = 0L
    private var warmupRequests: Long = 0L
    private var totalRttMs: Long = 0L
    private var totalServerMs: Long = 0L
    private var serverSampleCount: Long = 0L
    private var lastError: String = ""

    private val ring = LongArray(maxSamples)
    private var ringSize: Int = 0
    private var ringHead: Int = 0

    private val recentLogs = ArrayDeque<CloudCallLogEntry>(maxRecentLogs + 1)

    fun recordInfer(
        ok: Boolean,
        rttMs: Long,
        serverElapsedMs: Long = 0L,
        error: String = "",
        logEntry: CloudCallLogEntry? = null,
    ) {
        if (ok) {
            inferSuccess++
            lastError = ""
            val safeRtt = rttMs.coerceAtLeast(0L)
            totalRttMs += safeRtt
            ring[ringHead] = safeRtt
            ringHead = (ringHead + 1) % maxSamples
            if (ringSize < maxSamples) ringSize++
            if (serverElapsedMs > 0L) {
                totalServerMs += serverElapsedMs
                serverSampleCount++
            }
        } else {
            inferFailed++
            if (error.isNotBlank()) lastError = error.take(120)
        }
        if (logEntry != null) pushLog(logEntry)
    }

    fun recordWarmup(logEntry: CloudCallLogEntry? = null) {
        warmupRequests++
        if (logEntry != null) pushLog(logEntry)
    }

    fun clearLogs() {
        recentLogs.clear()
    }

    fun reset() {
        inferSuccess = 0L
        inferFailed = 0L
        warmupRequests = 0L
        totalRttMs = 0L
        totalServerMs = 0L
        serverSampleCount = 0L
        lastError = ""
        ringSize = 0
        ringHead = 0
        recentLogs.clear()
    }

    private fun pushLog(entry: CloudCallLogEntry) {
        recentLogs.addFirst(entry)
        while (recentLogs.size > maxRecentLogs) {
            recentLogs.removeLast()
        }
    }

    fun snapshot(): CloudNetworkStatsSnapshot {
        val total = inferSuccess + inferFailed + warmupRequests
        val avgRtt = if (inferSuccess > 0L) totalRttMs / inferSuccess else 0L
        val avgSrv = if (serverSampleCount > 0L) totalServerMs / serverSampleCount else 0L
        val p95: Long
        val p99: Long
        if (ringSize == 0) {
            p95 = 0L
            p99 = 0L
        } else {
            val sorted = LongArray(ringSize)
            if (ringSize < maxSamples) {
                ring.copyInto(sorted, 0, 0, ringSize)
            } else {
                ring.copyInto(sorted, 0, 0, maxSamples)
            }
            sorted.sort()
            p95 = percentile(sorted, 95.0)
            p99 = percentile(sorted, 99.0)
        }
        return CloudNetworkStatsSnapshot(
            totalRequests = total,
            inferSuccess = inferSuccess,
            inferFailed = inferFailed,
            warmupRequests = warmupRequests,
            avgLatencyMs = avgRtt,
            p95LatencyMs = p95,
            p99LatencyMs = p99,
            avgServerMs = avgSrv,
            sampleCount = ringSize,
            lastError = lastError,
            recentLogs = recentLogs.toList(),
        )
    }

    /** 按时间顺序导出最近样本（旧→新），供 SharedPreferences 紧凑持久化。 */
    fun exportSamplesCsv(): String {
        if (ringSize == 0) return ""
        val sb = StringBuilder(ringSize * 5)
        val start = if (ringSize < maxSamples) 0 else ringHead
        for (i in 0 until ringSize) {
            if (i > 0) sb.append(',')
            sb.append(ring[(start + i) % maxSamples])
        }
        return sb.toString()
    }

    fun exportLogsJson(): String {
        if (recentLogs.isEmpty()) return ""
        val arr = JSONArray()
        for (e in recentLogs) {
            val obj = JSONObject()
                .put("ts", e.timestampMs)
                .put("op", e.op)
                .put("mode", e.mode)
                .put("py", e.pinyin)
                .put("pre", e.preedit)
                .put("ctx", e.context)
                .put("ok", e.ok)
                .put("best", e.best)
                .put("rtt", e.roundTripMs)
                .put("srv", e.serverElapsedMs)
                .put("err", e.error)
            if (e.localCandidates.isNotEmpty()) {
                val a = JSONArray()
                e.localCandidates.forEach { a.put(it) }
                obj.put("lc", a)
            }
            if (e.generated.isNotEmpty()) {
                val a = JSONArray()
                e.generated.forEach { a.put(it) }
                obj.put("gen", a)
            }
            if (e.reranked.isNotEmpty()) {
                val a = JSONArray()
                e.reranked.forEach { a.put(it) }
                obj.put("rr", a)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun restore(
        inferSuccess: Long,
        inferFailed: Long,
        warmupRequests: Long,
        totalRttMs: Long,
        totalServerMs: Long,
        serverSampleCount: Long,
        samplesCsv: String,
        logsJson: String = "",
    ) {
        reset()
        this.inferSuccess = inferSuccess.coerceAtLeast(0L)
        this.inferFailed = inferFailed.coerceAtLeast(0L)
        this.warmupRequests = warmupRequests.coerceAtLeast(0L)
        this.totalRttMs = totalRttMs.coerceAtLeast(0L)
        this.totalServerMs = totalServerMs.coerceAtLeast(0L)
        this.serverSampleCount = serverSampleCount.coerceAtLeast(0L)
        if (samplesCsv.isNotBlank()) {
            for (part in samplesCsv.split(',')) {
                val v = part.trim().toLongOrNull() ?: continue
                if (v < 0L) continue
                ring[ringHead] = v
                ringHead = (ringHead + 1) % maxSamples
                if (ringSize < maxSamples) ringSize++
            }
        }
        if (logsJson.isNotBlank()) {
            runCatching {
                val arr = JSONArray(logsJson)
                fun strList(o: JSONObject, key: String): List<String> {
                    val a = o.optJSONArray(key) ?: return emptyList()
                    return List(a.length()) { a.optString(it) }.filter { it.isNotEmpty() }
                }
                val lim = minOf(arr.length(), maxRecentLogs)
                for (i in 0 until lim) {
                    val o = arr.optJSONObject(i) ?: continue
                    recentLogs.addLast(
                        CloudCallLogEntry(
                            timestampMs = o.optLong("ts", 0L),
                            op = o.optString("op", "infer"),
                            mode = o.optString("mode", ""),
                            pinyin = o.optString("py", ""),
                            preedit = o.optString("pre", ""),
                            context = o.optString("ctx", ""),
                            localCandidates = strList(o, "lc"),
                            ok = o.optBoolean("ok", false),
                            best = o.optString("best", ""),
                            generated = strList(o, "gen"),
                            reranked = strList(o, "rr"),
                            roundTripMs = o.optLong("rtt", 0L),
                            serverElapsedMs = o.optLong("srv", 0L),
                            error = o.optString("err", ""),
                        )
                    )
                }
            }
        }
    }

    internal fun rawCounters(): RawCounters = RawCounters(
        inferSuccess = inferSuccess,
        inferFailed = inferFailed,
        warmupRequests = warmupRequests,
        totalRttMs = totalRttMs,
        totalServerMs = totalServerMs,
        serverSampleCount = serverSampleCount,
    )

    internal data class RawCounters(
        val inferSuccess: Long,
        val inferFailed: Long,
        val warmupRequests: Long,
        val totalRttMs: Long,
        val totalServerMs: Long,
        val serverSampleCount: Long,
    )

    companion object {
        const val MAX_SAMPLES = 512
        const val MAX_RECENT_LOGS = 10

        internal fun percentile(sorted: LongArray, p: Double): Long {
            if (sorted.isEmpty()) return 0L
            val rank = ceil((p / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}

/**
 * 私有云端请求统计与最近 10 次调用记录持久化管理（独立存于 `cyime_cloud_stats`）。
 */
object CloudNetworkStats {
    private const val PREFS_NAME = "cyime_cloud_stats"
    private const val KEY_INFER_SUCCESS = "infer_success"
    private const val KEY_INFER_FAILED = "infer_failed"
    private const val KEY_WARMUP = "warmup"
    private const val KEY_TOTAL_RTT = "total_rtt_ms"
    private const val KEY_TOTAL_SERVER = "total_server_ms"
    private const val KEY_SERVER_COUNT = "server_count"
    private const val KEY_SAMPLES_CSV = "samples_csv"
    private const val KEY_RECENT_LOGS_JSON = "recent_logs_json"

    private val lock = Any()
    private val accumulator = CloudStatsAccumulator()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var loaded: Boolean = false

    private val _state = MutableStateFlow(CloudNetworkStatsSnapshot())
    val state: StateFlow<CloudNetworkStatsSnapshot> = _state.asStateFlow()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val app = context.applicationContext
            appContext = app
            val p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            accumulator.restore(
                inferSuccess = p.getLong(KEY_INFER_SUCCESS, 0L),
                inferFailed = p.getLong(KEY_INFER_FAILED, 0L),
                warmupRequests = p.getLong(KEY_WARMUP, 0L),
                totalRttMs = p.getLong(KEY_TOTAL_RTT, 0L),
                totalServerMs = p.getLong(KEY_TOTAL_SERVER, 0L),
                serverSampleCount = p.getLong(KEY_SERVER_COUNT, 0L),
                samplesCsv = p.getString(KEY_SAMPLES_CSV, "").orEmpty(),
                logsJson = p.getString(KEY_RECENT_LOGS_JSON, "").orEmpty(),
            )
            loaded = true
            _state.value = accumulator.snapshot()
        }
    }

    fun snapshot(context: Context? = null): CloudNetworkStatsSnapshot {
        if (context != null) ensureLoaded(context)
        return synchronized(lock) { accumulator.snapshot() }
    }

    fun recordInfer(
        ok: Boolean,
        rttMs: Long,
        serverElapsedMs: Long = 0L,
        error: String = "",
        logEntry: CloudCallLogEntry? = null,
    ) {
        val snap: CloudNetworkStatsSnapshot
        val raw: CloudStatsAccumulator.RawCounters
        val csv: String
        val logsJson: String
        synchronized(lock) {
            accumulator.recordInfer(
                ok = ok,
                rttMs = rttMs,
                serverElapsedMs = serverElapsedMs,
                error = error,
                logEntry = logEntry,
            )
            snap = accumulator.snapshot()
            raw = accumulator.rawCounters()
            csv = accumulator.exportSamplesCsv()
            logsJson = accumulator.exportLogsJson()
        }
        _state.value = snap
        persist(raw, csv, logsJson)
    }

    fun recordWarmup(logEntry: CloudCallLogEntry? = null) {
        val snap: CloudNetworkStatsSnapshot
        val raw: CloudStatsAccumulator.RawCounters
        val csv: String
        val logsJson: String
        synchronized(lock) {
            accumulator.recordWarmup(logEntry = logEntry)
            snap = accumulator.snapshot()
            raw = accumulator.rawCounters()
            csv = accumulator.exportSamplesCsv()
            logsJson = accumulator.exportLogsJson()
        }
        _state.value = snap
        persist(raw, csv, logsJson)
    }

    fun clearLogs(context: Context? = null) {
        if (context != null && appContext == null) {
            appContext = context.applicationContext
        }
        val snap: CloudNetworkStatsSnapshot
        val raw: CloudStatsAccumulator.RawCounters
        val csv: String
        synchronized(lock) {
            accumulator.clearLogs()
            snap = accumulator.snapshot()
            raw = accumulator.rawCounters()
            csv = accumulator.exportSamplesCsv()
        }
        _state.value = snap
        persist(raw, csv, "")
    }

    fun reset(context: Context? = null) {
        if (context != null && appContext == null) {
            appContext = context.applicationContext
        }
        synchronized(lock) {
            accumulator.reset()
            loaded = true
            _state.value = accumulator.snapshot()
        }
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
    }

    private fun persist(raw: CloudStatsAccumulator.RawCounters, csv: String, logsJson: String) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_INFER_SUCCESS, raw.inferSuccess)
            .putLong(KEY_INFER_FAILED, raw.inferFailed)
            .putLong(KEY_WARMUP, raw.warmupRequests)
            .putLong(KEY_TOTAL_RTT, raw.totalRttMs)
            .putLong(KEY_TOTAL_SERVER, raw.totalServerMs)
            .putLong(KEY_SERVER_COUNT, raw.serverSampleCount)
            .putString(KEY_SAMPLES_CSV, csv)
            .putString(KEY_RECENT_LOGS_JSON, logsJson)
            .apply()
    }
}
