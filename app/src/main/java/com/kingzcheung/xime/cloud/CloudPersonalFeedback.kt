package com.kingzcheung.xime.cloud

import android.content.Context
import android.os.SystemClock
import com.kingzcheung.xime.settings.IncognitoState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 个人选词偏好 & 退格重打纠错跟踪器（纯 Kotlin 状态机，便于 JVM 单测）。
 *
 * 捕获两类高质量学习信号：
 * 1. **选词偏好（select）**：某拼音 + 上文下用户最终选了哪个词（本地选词或点选 ☁ 推荐词）；
 * 2. **退格纠错（correct）**：上屏后 6 秒内立刻退格删掉刚上屏的中文词，并在 8 秒内重新上屏了新词，
 *    自动配对 `(wrong_pinyin, wrong_text) -> (right_pinyin, right_text)`，教云端记住你的高频手滑与误选。
 */
internal class PersonalFeedbackTracker(
    private val rejectWindowMs: Long = 6_000L,
    private val retypeWindowMs: Long = 8_000L,
) {
    data class LastCommit(
        val pinyin: String,
        val text: String,
        val contextBefore: String,
        val committedAtMs: Long,
        var deletedChars: Int = 0,
    )

    data class PendingCorrection(
        val wrongPinyin: String,
        val wrongText: String,
        val contextBefore: String,
        val deletedAtMs: Long,
    )

    sealed interface FeedbackEvent {
        data class Select(
            val pinyin: String,
            val text: String,
            val context: String,
            val source: String,
        ) : FeedbackEvent

        data class Correct(
            val wrongPinyin: String,
            val wrongText: String,
            val rightPinyin: String,
            val rightText: String,
            val context: String,
        ) : FeedbackEvent
    }

    private var lastCommit: LastCommit? = null
    private var pendingCorrection: PendingCorrection? = null

    @Synchronized
    fun onCommit(
        pinyin: String,
        text: String,
        contextBefore: String,
        source: String,
        nowMs: Long,
    ): List<FeedbackEvent> {
        val cleanPinyin = pinyin.lowercase().filter { it in 'a'..'z' }
        val cleanText = text.trim()
        if (cleanPinyin.isEmpty() || cleanText.isEmpty() || !containsHan(cleanText)) {
            lastCommit = null
            return emptyList()
        }
        val trimmedCtx = contextBefore.takeLast(32)
        val events = ArrayList<FeedbackEvent>(2)

        val pending = pendingCorrection
        pendingCorrection = null
        if (pending != null &&
            nowMs - pending.deletedAtMs <= retypeWindowMs &&
            pending.wrongText != cleanText
        ) {
            events += FeedbackEvent.Correct(
                wrongPinyin = pending.wrongPinyin,
                wrongText = pending.wrongText,
                rightPinyin = cleanPinyin,
                rightText = cleanText,
                context = pending.contextBefore.ifEmpty { trimmedCtx },
            )
        }

        events += FeedbackEvent.Select(
            pinyin = cleanPinyin,
            text = cleanText,
            context = trimmedCtx,
            source = source,
        )

        lastCommit = LastCommit(
            pinyin = cleanPinyin,
            text = cleanText,
            contextBefore = trimmedCtx,
            committedAtMs = nowMs,
        )
        return events
    }

    /**
     * 非组词状态下用户按退格删除正文时调用。
     * 当刚上屏的中文词在 [rejectWindowMs] 内被删掉一半以上（或全部删光）时，登记为待配对纠错。
     */
    @Synchronized
    fun onBodyBackspace(nowMs: Long) {
        val last = lastCommit ?: return
        if (nowMs - last.committedAtMs > rejectWindowMs) {
            lastCommit = null
            return
        }
        last.deletedChars++
        val totalChars = last.text.codePointCount(0, last.text.length)
        if (last.deletedChars >= totalChars || (totalChars >= 2 && last.deletedChars * 2 >= totalChars)) {
            pendingCorrection = PendingCorrection(
                wrongPinyin = last.pinyin,
                wrongText = last.text,
                contextBefore = last.contextBefore,
                deletedAtMs = nowMs,
            )
            if (last.deletedChars >= totalChars) {
                lastCommit = null
            }
        }
    }

    @Synchronized
    fun reset() {
        lastCommit = null
        pendingCorrection = null
    }

    private fun containsHan(s: String): Boolean =
        s.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
}

/** 异步上报个人学习与纠错反馈到私有云端（无痕/密码框零上报，永不阻塞打字）。 */
object CloudPersonalFeedback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracker = PersonalFeedbackTracker()

    fun onCommit(
        context: Context,
        pinyin: String,
        text: String,
        contextBefore: String,
        source: String,
    ) {
        if (IncognitoState.active || IncognitoState.passwordField || IncognitoState.sensitiveEditor) {
            tracker.reset()
            return
        }
        val settings = CloudImeConfig.load(context)
        if (!settings.isActive) return
        val events = tracker.onCommit(
            pinyin = pinyin,
            text = text,
            contextBefore = if (settings.sendContext) contextBefore else "",
            source = source,
            nowMs = SystemClock.uptimeMillis(),
        )
        if (events.isEmpty()) return
        scope.launch {
            for (ev in events) {
                val payload = when (ev) {
                    is PersonalFeedbackTracker.FeedbackEvent.Select -> JSONObject().apply {
                        put("op", "feedback")
                        put("kind", "select")
                        put("pinyin", ev.pinyin)
                        put("text", ev.text)
                        if (ev.context.isNotEmpty()) put("context", ev.context)
                        put("source", ev.source)
                    }
                    is PersonalFeedbackTracker.FeedbackEvent.Correct -> JSONObject().apply {
                        put("op", "feedback")
                        put("kind", "correct")
                        put("wrong_pinyin", ev.wrongPinyin)
                        put("wrong_text", ev.wrongText)
                        put("right_pinyin", ev.rightPinyin)
                        put("right_text", ev.rightText)
                        if (ev.context.isNotEmpty()) put("context", ev.context)
                    }
                }
                CloudCandidateClient.sendFeedback(settings, payload)
            }
        }
    }

    fun onBodyBackspace() {
        tracker.onBodyBackspace(SystemClock.uptimeMillis())
    }

    fun reset() {
        tracker.reset()
    }
}
