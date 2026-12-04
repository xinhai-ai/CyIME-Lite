package com.kingzcheung.xime.cloud

import android.os.SystemClock
import android.util.Log
import com.kingzcheung.xime.service.CandidateAction
import com.kingzcheung.xime.service.CandidateState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class CloudInferResponse(
    val ok: Boolean,
    val mode: String = "",
    val best: String = "",
    val generated: List<String> = emptyList(),
    val reranked: List<String> = emptyList(),
    val serverElapsedMs: Long = 0L,
    val roundTripMs: Long = 0L,
    val error: String = "",
    val confidence: Double = 1.0,
)

/**
 * 私有云端异步推理客户端（基于系统 HttpURLConnection Keep-Alive，零额外依赖）。
 *
 * 特性：
 * - 支持华为云 FunctionGraph `InvokeFunction`（`SDK-HMAC-SHA256`）与通用 HTTP 接口
 * - 自动兼容 FunctionGraph 外层 `{"result": "..."}` 包装与直接 JSON 响应
 * - 弹键盘 `/warmup` 预热节流（每 3 分钟最多一次），隐藏 Serverless 冷启动
 * - 连续失败自动退避 30 秒，断网或弱网时零阻塞、零报错干扰打字
 */
object CloudCandidateClient {
    private const val TAG = "CloudCandidateClient"
    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 4000
    private const val WARMUP_TIMEOUT_MS = 18000
    private const val WARMUP_COOLDOWN_MS = 120_000L
    private const val FAILURE_BACKOFF_MS = 30_000L

    private val lastWarmupAt = AtomicLong(0L)
    private val consecutiveFailures = AtomicLong(0L)
    private val backoffUntil = AtomicLong(0L)
    private val activeWarmup = AtomicReference<CompletableDeferred<Boolean>?>(null)

    fun resetBackoff() {
        consecutiveFailures.set(0L)
        backoffUntil.set(0L)
    }

    /**
     * 若当前有后台预热正在冷启动，则可取消地等待其完成（避免并发拉起第 2 个冷实例导致 timeout）。
     * - 无在途预热：立即返回 true；
     * - 预热成功完成：返回 true，后续推理直接复用已热实例与 Keep-Alive 长连接；
     * - 预热失败或超时：返回 false，调用方跳过本次推理（不记入失败）。
     */
    suspend fun awaitWarmupIfRunning(maxWaitMs: Long = 5000L): Boolean {
        val pending = activeWarmup.get() ?: return true
        if (pending.isCompleted) return pending.getCompleted()
        return withTimeoutOrNull(maxWaitMs) { pending.await() } ?: false
    }

    internal fun setActiveWarmupForTest(deferred: CompletableDeferred<Boolean>?) {
        activeWarmup.set(deferred)
    }

    private fun usesWebSocket(settings: CloudImeSettings): Boolean =
        settings.provider == CloudProvider.WEBSOCKET ||
            (settings.provider == CloudProvider.GENERIC_HTTP &&
                (settings.httpUrl.startsWith("wss://", ignoreCase = true) ||
                    settings.httpUrl.startsWith("ws://", ignoreCase = true)))

    /** 键盘弹起时后台静默预热/建立长连接（不阻塞任何输入）。 */
    fun warmupIfNeeded(settings: CloudImeSettings) {
        if (!settings.isActive) return
        val now = SystemClock.uptimeMillis()
        if (now < backoffUntil.get()) return

        // WebSocket 模式：键盘唤出即立刻建立/复用长连接（已连接则 0 ms 跳过，未连接则立刻后台握手）
        if (usesWebSocket(settings)) {
            if (CloudWebSocketClient.isConnected) return
            val t0 = SystemClock.elapsedRealtime()
            val ok = CloudWebSocketClient.ensureConnected(settings.httpUrl, settings.httpToken)
            val rtt = SystemClock.elapsedRealtime() - t0
            CloudNetworkStats.recordWarmup(
                logEntry = CloudCallLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    op = "warmup",
                    mode = settings.mode.id,
                    ok = ok,
                    roundTripMs = rtt,
                    error = if (ok) "" else "WS 握手失败",
                )
            )
            if (ok) consecutiveFailures.set(0L)
            return
        }

        val prev = lastWarmupAt.get()
        if (prev != 0L && now - prev < WARMUP_COOLDOWN_MS) return
        if (!lastWarmupAt.compareAndSet(prev, now)) return

        val gate = CompletableDeferred<Boolean>()
        if (!activeWarmup.compareAndSet(null, gate)) return

        val body = JSONObject()
            .put("op", "warmup")
            .put("mode", settings.mode.id)
            .toString()
        val t0 = SystemClock.elapsedRealtime()
        var succeeded = false
        var serverMs = 0L
        var errMsg = ""
        try {
            val raw = postJson(settings, body, connectMs = CONNECT_TIMEOUT_MS, readMs = WARMUP_TIMEOUT_MS)
            val parsed = runCatching { parseResponse(raw, 0L) }.getOrNull()
            serverMs = parsed?.serverElapsedMs ?: 0L
            consecutiveFailures.set(0L)
            lastWarmupAt.set(SystemClock.uptimeMillis())
            succeeded = true
        } catch (e: Exception) {
            // 预热失败时恢复节流时间戳，下次弹键盘可重试
            lastWarmupAt.compareAndSet(now, prev)
            errMsg = e.message ?: e.javaClass.simpleName
            Log.d(TAG, "warmup skipped: $errMsg")
        } finally {
            val rtt = SystemClock.elapsedRealtime() - t0
            CloudNetworkStats.recordWarmup(
                logEntry = CloudCallLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    op = "warmup",
                    mode = settings.mode.id,
                    ok = succeeded,
                    roundTripMs = rtt,
                    serverElapsedMs = serverMs,
                    error = errMsg,
                )
            )
            gate.complete(succeeded)
            activeWarmup.compareAndSet(gate, null)
        }
    }

    /** 执行一次云端推理（应在 Dispatchers.IO 线程调用）。 */
    fun infer(
        settings: CloudImeSettings,
        pinyin: String,
        preedit: String,
        contextBefore: String,
        localCandidates: List<String>,
        beam: Int = 3,
        ignoreBackoff: Boolean = false,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        contextAfter: String = "",
    ): CloudInferResponse {
        if (!settings.isActive) return CloudInferResponse(ok = false, error = "未启用或未配置云端参数")
        val now = SystemClock.uptimeMillis()
        if (!ignoreBackoff && now < backoffUntil.get()) {
            return CloudInferResponse(ok = false, error = "backoff")
        }

        val trimmedContext = if (settings.sendContext && contextBefore.isNotEmpty()) contextBefore.takeLast(64) else ""
        val trimmedAfter = if (settings.sendContext && contextAfter.isNotEmpty()) contextAfter.take(24) else ""
        val sentLocalCands = localCandidates.take(12)
        val payloadObj = JSONObject().apply {
            put("op", "infer")
            put("mode", settings.mode.id)
            put("pinyin", pinyin)
            put("preedit", preedit)
            if (trimmedContext.isNotEmpty()) {
                put("context", trimmedContext)
            }
            if (trimmedAfter.isNotEmpty()) {
                put("context_after", trimmedAfter)
            }
            if (sentLocalCands.isNotEmpty()) {
                val arr = JSONArray()
                sentLocalCands.forEach { arr.put(it) }
                put("candidates", arr)
            }
            put("beam", beam)
        }

        val t0 = SystemClock.elapsedRealtime()
        return try {
            val raw = if (usesWebSocket(settings)) {
                CloudWebSocketClient.sendRequest(
                    url = settings.httpUrl,
                    token = settings.httpToken,
                    payload = payloadObj,
                    readTimeoutMs = readTimeoutMs,
                )
            } else {
                postJson(settings, payloadObj.toString(), connectMs = CONNECT_TIMEOUT_MS, readMs = readTimeoutMs)
            }
            val rtt = SystemClock.elapsedRealtime() - t0
            val parsed = parseResponse(raw, rtt)
            CloudNetworkStats.recordInfer(
                ok = parsed.ok,
                rttMs = rtt,
                serverElapsedMs = parsed.serverElapsedMs,
                error = parsed.error,
                logEntry = CloudCallLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    op = "infer",
                    mode = settings.mode.id,
                    pinyin = pinyin,
                    preedit = preedit,
                    context = trimmedContext,
                    localCandidates = sentLocalCands.take(5),
                    ok = parsed.ok,
                    best = parsed.best,
                    generated = parsed.generated.take(3),
                    reranked = parsed.reranked.take(4),
                    roundTripMs = rtt,
                    serverElapsedMs = parsed.serverElapsedMs,
                    error = parsed.error,
                ),
            )
            if (parsed.ok) {
                consecutiveFailures.set(0L)
                backoffUntil.set(0L)
                lastWarmupAt.set(SystemClock.uptimeMillis())
            } else {
                recordFailure()
            }
            parsed
        } catch (e: Exception) {
            val rtt = SystemClock.elapsedRealtime() - t0
            val errMsg = e.message ?: e.javaClass.simpleName
            CloudNetworkStats.recordInfer(
                ok = false,
                rttMs = rtt,
                error = errMsg,
                logEntry = CloudCallLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    op = "infer",
                    mode = settings.mode.id,
                    pinyin = pinyin,
                    preedit = preedit,
                    context = trimmedContext,
                    localCandidates = sentLocalCands.take(5),
                    ok = false,
                    roundTripMs = rtt,
                    error = errMsg,
                ),
            )
            recordFailure()
            CloudInferResponse(
                ok = false,
                roundTripMs = rtt,
                error = errMsg,
            )
        }
    }

    /** 静默上报个人选词或退格重打纠错反馈给私有云端（应在 Dispatchers.IO 调用，绝不阻塞输入）。 */
    fun sendFeedback(settings: CloudImeSettings, payload: JSONObject): Boolean {
        if (!settings.isActive) return false
        val now = SystemClock.uptimeMillis()
        if (now < backoffUntil.get()) return false
        return try {
            if (usesWebSocket(settings)) {
                if (!CloudWebSocketClient.isConnected) return false
                CloudWebSocketClient.sendRequest(
                    url = settings.httpUrl,
                    token = settings.httpToken,
                    payload = payload,
                    readTimeoutMs = 1200,
                )
            } else {
                postJson(settings, payload.toString(), connectMs = 1000, readMs = 1200)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun recordFailure() {
        val n = consecutiveFailures.incrementAndGet()
        if (n >= 3L) {
            backoffUntil.set(SystemClock.uptimeMillis() + FAILURE_BACKOFF_MS)
        }
    }

    private fun postJson(settings: CloudImeSettings, jsonBody: String, connectMs: Int, readMs: Int): String {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val urlStr: String
        val headers: Map<String, String>
        when (settings.provider) {
            CloudProvider.HUAWEI_FG -> {
                val signed = HuaweiSigner.signPost(
                    region = settings.huaweiRegion,
                    projectId = settings.huaweiProjectId,
                    functionUrn = settings.huaweiFunctionUrn,
                    ak = settings.huaweiAk,
                    sk = settings.huaweiSk,
                    body = bodyBytes,
                )
                urlStr = signed.url
                headers = signed.headers
            }
            CloudProvider.WEBSOCKET, CloudProvider.GENERIC_HTTP -> {
                urlStr = settings.httpUrl
                val map = linkedMapOf("Content-Type" to "application/json; charset=utf-8")
                if (settings.httpToken.isNotBlank()) {
                    map["Authorization"] = "Bearer ${settings.httpToken}"
                }
                headers = map
            }
        }

        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            useCaches = false
            connectTimeout = connectMs
            readTimeout = readMs
            setFixedLengthStreamingMode(bodyBytes.size)
            setRequestProperty("Connection", "keep-alive")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        var shouldDisconnect = false
        try {
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.use { input ->
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                val bis = BufferedInputStream(input)
                while (true) {
                    val n = bis.read(chunk)
                    if (n < 0) break
                    if (buf.size() < 256 * 1024) {
                        buf.write(chunk, 0, n)
                    }
                    // 即使超出 256 KB 仍读完剩余字节，保证底层 Keep-Alive 连接可安全归还连接池
                }
                buf.toString(StandardCharsets.UTF_8.name())
            }.orEmpty()
            if (code !in 200..299) {
                shouldDisconnect = true
                throw IllegalStateException("HTTP $code: ${text.take(200)}")
            }
            // 正常 2xx 且响应流已完整读至 EOF 并关闭：不调 disconnect()，让 Android 连接池复用 TCP+TLS 长连接
            return text
        } catch (e: Exception) {
            shouldDisconnect = true
            throw e
        } finally {
            if (shouldDisconnect) conn.disconnect()
        }
    }

    /** 解析返回 JSON：自动解包华为云 FunctionGraph `{"result": "..."}` 外壳。 */
    internal fun parseResponse(raw: String, roundTripMs: Long): CloudInferResponse {
        val root = JSONObject(raw)
        val inner: JSONObject = when (val res = root.opt("result")) {
            is JSONObject -> res
            is String -> {
                val trimmed = res.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else root
            }
            else -> root
        }
        val ok = inner.optBoolean("ok", false)
        if (!ok) {
            val err = inner.optString("error").ifBlank { root.optString("error_msg").ifBlank { "未知错误" } }
            return CloudInferResponse(ok = false, roundTripMs = roundTripMs, error = err)
        }
        fun stringList(key: String): List<String> {
            val arr = inner.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
        }
        return CloudInferResponse(
            ok = true,
            mode = inner.optString("mode", ""),
            best = inner.optString("best", ""),
            generated = stringList("generated"),
            reranked = stringList("reranked"),
            serverElapsedMs = inner.optLong("elapsed_ms", 0L),
            roundTripMs = roundTripMs,
            confidence = inner.optDouble("confidence", 1.0),
        )
    }

    /**
     * 将云端结果安全合并到当前 [CandidateState]（纯函数，易于单测）：
     * - **永不修改或重排本地候选列表**（`candidates` / `candidateComments` / `candidateActions` 保持原样），
     *   彻底消除“原本想点第 2 个候选、云端到达后移位误触”的问题；
     * - 当云端推荐与本地首选一致时，仅置位 `cloudConfirmsTop = true`（零宽度变化）；
     * - 当云端推荐与本地首选不同且通过质量守卫时，写入独立 `cloudSuggestion` 槽位（展示为候选栏上方独立 `☁` 胶囊），
     *   若该词已存在于本地 Rime 候选中则复用其 `CandidateAction.engine(origIdx)` 以保留 Rime 词频学习，否则使用 `CandidateAction.plugin(chosen)`。
     */
    fun mergeIntoState(
        current: CandidateState,
        expectedRevision: Long,
        expectedInput: String,
        response: CloudInferResponse,
    ): CandidateState? {
        if (!response.ok) return null
        // 允许同编码下的停顿纠错（omission）推进 engineRevision，但严格拒绝旧版本、换码或已翻页状态
        if (current.engineRevision < expectedRevision || current.inputText != expectedInput || current.hasPrevPage) return null
        if (!current.isComposing || current.candidates.isEmpty()) return null

        val origCands = current.candidates
        val origActions = if (current.candidateActions.size == origCands.size) {
            current.candidateActions
        } else {
            origCands.indices.map { CandidateAction.engine(it) }
        }

        val actionByText = HashMap<String, CandidateAction>(origCands.size * 2)
        for (i in origCands.indices) {
            actionByText.putIfAbsent(origCands[i], origActions[i])
        }

        fun isAcceptable(text: String): Boolean =
            text.isNotBlank() && (text in actionByText || CloudPinyinNormalizer.isCleanGeneratedCandidate(text))

        val chosen: String = when (response.mode) {
            CloudModelMode.TONGBIAN.id -> {
                response.generated.firstOrNull { isAcceptable(it) } ?: return null
            }
            CloudModelMode.ZHIYI.id -> {
                if (response.reranked.isEmpty()) return null
                response.reranked.firstOrNull { isAcceptable(it) } ?: return null
            }
            CloudModelMode.BOTH.id -> {
                response.best.takeIf { isAcceptable(it) }
                    ?: response.reranked.firstOrNull { isAcceptable(it) }
                    ?: response.generated.firstOrNull { isAcceptable(it) }
                    ?: return null
            }
            else -> return null
        }

        // 云端与本地首选一致：不弹多余胶囊，仅静默标记确认，所有候选坐标 0 偏移
        if (chosen == origCands[0]) {
            if (current.cloudSuggestion.isEmpty() && current.cloudSuggestionInput == expectedInput && current.cloudConfirmsTop) {
                return null
            }
            return current.copy(
                cloudSuggestion = "",
                cloudSuggestionInput = expectedInput,
                cloudSuggestionAction = null,
                cloudConfirmsTop = true,
            )
        }

        // 仅当置信度足够（避免与本地首选微弱平局时反复弹无意义提示）才展示独立 ☁ 推荐胶囊
        if (response.confidence < 0.08 && chosen in actionByText) {
            return null
        }

        val action = actionByText[chosen] ?: CandidateAction.plugin(chosen)
        if (current.cloudSuggestion == chosen &&
            current.cloudSuggestionInput == expectedInput &&
            current.cloudSuggestionAction == action &&
            !current.cloudConfirmsTop
        ) {
            return null
        }
        return current.copy(
            cloudSuggestion = chosen,
            cloudSuggestionInput = expectedInput,
            cloudSuggestionAction = action,
            cloudConfirmsTop = false,
        )
    }
}
