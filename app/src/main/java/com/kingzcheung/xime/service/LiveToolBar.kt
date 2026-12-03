package com.kingzcheung.xime.service

/**
 * 实时翻译栏（极简离线版空实现：无插件、无在线/离线翻译、无模型下载）。
 */
internal class LiveToolBar(private val service: XimeInputMethodService) {
    fun reset() = Unit

    fun onTextChanged(text: String) = Unit

    fun retranslate() = Unit

    fun finish() = Unit

    fun leave() = Unit

    fun enter() = Unit

    fun userMovedHostCaret(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ): Boolean = false

    fun close() = Unit

    companion object {
        const val OWN_WRITE_MS = 500L
        const val PAUSE_MS = 600L
    }
}

internal fun liveBarCaretMovedByUser(
    oldSelStart: Int,
    oldSelEnd: Int,
    newSelStart: Int,
    newSelEnd: Int,
    candidatesStart: Int,
    candidatesEnd: Int,
    wroteComposing: Boolean,
    sinceLastWriteMs: Long,
): Boolean {
    if (oldSelStart == newSelStart && oldSelEnd == newSelEnd) return false
    if (sinceLastWriteMs in 0 until LiveToolBar.OWN_WRITE_MS) return false
    if (wroteComposing && candidatesStart >= 0 && newSelStart == newSelEnd && newSelEnd == candidatesEnd) return false
    return true
}

internal fun toolPanelSelectAction(key: String, option: String): String = "select:$key:$option"
