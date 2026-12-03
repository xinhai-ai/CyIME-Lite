package com.kingzcheung.xime.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 仿微信输入法默认主题（浅灰底 + 纯白键 + 中性灰功能键 + 微信绿回车键；配套微信暗黑风）。
 */
object WeTypeTheme {
    const val ID = "wetype"

    fun create(): KeyboardColorScheme = KeyboardColorScheme(
        id = ID,
        name = "微信风格",
        specialKeyLight = Color(0xFFC5C9D0),
        specialKeyDark = Color(0xFF2B2B2B),
        accentLight = Color(0xFF07C160),
        accentDark = Color(0xFF23C891),
        primaryLight = Color(0xFF07C160),
        primaryDark = Color(0xFF23C891),
        primaryContainerLight = Color(0xFFD9F3E6),
        primaryContainerDark = Color(0xFF1A3A2A),
        surfaceLight = Color(0xFFE5E6EB),
        surfaceDark = Color(0xFF191919),
        keyboardBgLight = Color(0xFFE5E6EB),
        keyboardBgDark = Color(0xFF191919),
        keyBgLight = Color(0xFFFFFFFF),
        keyBgDark = Color(0xFF383838),
        candidateBarBgLight = Color(0xFFE5E6EB),
        candidateBarBgDark = Color(0xFF191919),
        keyTextColorLight = Color(0xFF191919),
        keyTextColorDark = Color(0xFFF2F2F2),
        candidateTextColorLight = Color(0xFF191919),
        candidateTextColorDark = Color(0xFFF2F2F2),
        candidateSelectedTextColorLight = Color(0xFF07C160),
        candidateSelectedTextColorDark = Color(0xFF23C891),
        dividerColorLight = Color(0xFFD4D6DC),
        dividerColorDark = Color(0xFF2E2E2E),
        useThemeColors = true,
        enterKeyLight = Color(0xFF23C891),
        enterKeyDark = Color(0xFF07C160),
        specialKeyTextColorLight = Color(0xFF191919),
        specialKeyTextColorDark = Color(0xFFE8E8E8),
    )
}
