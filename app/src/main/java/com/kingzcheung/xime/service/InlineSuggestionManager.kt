package com.kingzcheung.xime.service

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.SurfaceControl
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlineContentView
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kingzcheung.xime.R
import java.util.concurrent.Executor
import com.kingzcheung.xime.platform.AndroidPlatform

/**
 * 进程内共享的 InlineSuggestion 视图缓存。
 *
 * [InlineSuggestion.inflate] 对同一个对象实例只能调用一次，重复调用会抛出
 * `IllegalStateException("Already called #inflate()")`。这里按对象缓存已
 * inflate 的 [InlineContentView]，跨重组/进出组合复用，并在建议更新或清除时
 * 释放旧视图对应的 surface。
 */
internal object InlineSuggestionViews {
    val views = mutableStateMapOf<InlineSuggestion, InlineContentView?>()

    private val inflateExecutor: Executor =
        Executor { command -> Handler(Looper.getMainLooper()).post(command) }

    @RequiresApi(Build.VERSION_CODES.R)
    fun inflate(suggestion: InlineSuggestion, context: Context, size: Size) {
        if (views[suggestion] != null) return
        suggestion.inflate(context, size, inflateExecutor) { contentView ->
            views[suggestion] = contentView
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun retain(keep: Collection<InlineSuggestion>) {
        val keepSet = keep.toSet()
        views.keys.filter { it !in keepSet }.forEach { release(it) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun releaseAll() {
        views.keys.toList().forEach { release(it) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun release(suggestion: InlineSuggestion) {
        views.remove(suggestion)?.surfaceControl?.let { sc ->
            SurfaceControl.Transaction().reparent(sc, null).apply()
        }
    }
}

class InlineSuggestionManager(private val context: Context) {

    var suggestions by mutableStateOf<List<InlineSuggestion>>(emptyList())
        private set

    var isAvailable: Boolean = false
        private set

    var candidateTextColorArgb: Int = Color.BLACK
    var labelTextColorArgb: Int = Color.GRAY
    var isDarkTheme: Boolean = false

    @RequiresApi(Build.VERSION_CODES.R)
    fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        return try {
            // 浅色/深色模式下均使用高对比度不透明实底卡片与清晰文字，
            // 不再对背景图标做 setTint(textColor)（此前会导致浅色发虚、深色背景与白字融为一体看不见）。
            val titleColor = if (isDarkTheme) Color.parseColor("#FFF2F2F2") else Color.parseColor("#FF191919")
            val subtitleColor = if (isDarkTheme) Color.parseColor("#FFB2B6BE") else Color.parseColor("#FF666A73")
            val chipDrawable = if (isDarkTheme) {
                R.drawable.bg_inline_suggestion_dark
            } else {
                R.drawable.bg_inline_suggestion_light
            }
            val chipBg = Icon.createWithResource(context, chipDrawable)
            val singleIconBg = Icon.createWithResource(context, chipDrawable)
            val density = context.resources.displayMetrics.density
            val padH = (12 * density).toInt()
            val padV = (4 * density).toInt()
            val iconMargin = (6 * density).toInt()
            val style = InlineSuggestionUi.newStyleBuilder()
                .setSingleIconChipStyle(
                    ViewStyle.Builder()
                        .setBackground(singleIconBg)
                        .setPadding((8 * density).toInt(), padV, (8 * density).toInt(), padV)
                        .build()
                )
                .setChipStyle(
                    ViewStyle.Builder()
                        .setBackground(chipBg)
                        .setPadding(padH, padV, padH, padV)
                        .build()
                )
                .setTitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(titleColor)
                        .setTextSize(14f)
                        .build()
                )
                .setSubtitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(subtitleColor)
                        .setTextSize(11.5f)
                        .build()
                )
                .setStartIconStyle(
                    ImageViewStyle.Builder()
                        .setLayoutMargin(0, 0, iconMargin, 0)
                        .build()
                )
                .setEndIconStyle(
                    ImageViewStyle.Builder()
                        .setLayoutMargin(iconMargin, 0, 0, 0)
                        .setTintList(ColorStateList.valueOf(subtitleColor))
                        .build()
                )
                .build()
            val styleBundle = UiVersions.newStylesBuilder()
                .addStyle(style)
                .build()
            // 最宽到屏幕宽：按内容排宽时，长账号、长邮箱也能整条显示（GitHub #117）。
            val spec = InlinePresentationSpec.Builder(
                Size(0, 0), Size(maxOf(800, context.resources.displayMetrics.widthPixels), 400)
            ).setStyle(styleBundle).build()
            InlineSuggestionsRequest.Builder(listOf(spec))
                .setMaxSuggestionCount(InlineSuggestionsRequest.SUGGESTION_COUNT_UNLIMITED)
                .build()
        } catch (e: Throwable) {
            Log.w("InlineSuggestionManager", "onCreateInlineSuggestionsRequest failed", e)
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        isAvailable = true
        val newSuggestions = response.inlineSuggestions
        // 空响应表示宿主撤销了建议（如用户开始输入），需清除旧建议
        if (newSuggestions.isEmpty() && suggestions.isEmpty()) {
            return true
        }
        suggestions = newSuggestions
        InlineSuggestionViews.retain(newSuggestions)
        return true
    }

    fun clear() {
        suggestions = emptyList()
        isAvailable = false
        if (AndroidPlatform.inlineSuggestions) {
            InlineSuggestionViews.releaseAll()
        }
    }
}
