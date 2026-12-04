package com.kingzcheung.xime.ui.settings

import androidx.compose.ui.Modifier

object SettingsRoutes {
    const val Main = "main"
    const val Theme = "theme"
    const val KeyEffect = "key_effect"
    const val Typing = "typing"
    const val Dictionary = "dictionary"
    const val ClipboardPanel = "clipboard_panel"
    const val CloudIme = "cloud_ime"
    const val Backup = "backup"
    const val PowerMemory = "power_memory"
    const val About = "about"

    // 兼容键盘菜单等旧路由常量，统一映射到精简后的核心页面
    const val Schema = Typing
    const val SmartPrediction = Typing
    const val LayoutDisplay = Theme
    const val ClipboardGroups = ClipboardPanel
    const val Performance = PowerMemory
    const val KeyboardResize = Theme
    const val ToolbarArrange = Theme
}

internal fun Modifier.settingsSearchAnchor(key: String?): Modifier = this
