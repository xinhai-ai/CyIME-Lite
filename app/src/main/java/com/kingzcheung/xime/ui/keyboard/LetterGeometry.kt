package com.kingzcheung.xime.ui.keyboard

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.keyboard.encodeLetterNeighbors

/** Main-thread layout collector. Only immutable encoded maps cross into the input queue. */
class LetterGeometry(private val publish: (String) -> Unit) {
    private val keys = mutableMapOf<Char, LetterKeyRect>()
    fun place(text: String, rect: Rect) {
        val key = text.lowercase().singleOrNull()?.takeIf { it in 'a'..'z' } ?: return
        val measured = LetterKeyRect(rect.left, rect.top, rect.width, rect.height)
        if (keys.put(key, measured) != measured) publish(encodeLetterNeighbors(keys))
    }

    /** 当前各字母键的根坐标矩形（滑行识别用）。 */
    fun snapshot(): Map<Char, LetterKeyRect> = keys.toMap()
}

val LocalLetterGeometry = staticCompositionLocalOf<LetterGeometry?> { null }

/**
 * 26 键全拼动态热区解析器（仅在中文 26 键全拼下提供，其余模式为 null 零开销）。
 * 参数：(rawLetter, touchXInKeyboard, touchYInKeyboard) -> resolvedLetter
 */
val LocalDynamicLetterTap = staticCompositionLocalOf<((Char, Float, Float) -> Char)?> { null }
