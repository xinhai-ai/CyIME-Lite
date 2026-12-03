package com.kingzcheung.xime.keyboard

/**
 * 工具栏按钮统一模型（极简离线版仅使用内置按钮）。
 */
sealed class ToolbarButtonItem {
    abstract val id: String
    abstract val label: String

    data class Builtin(val button: ToolbarButton) : ToolbarButtonItem() {
        override val id: String get() = button.id
        override val label: String get() = button.label
    }

    data class Plugin(
        override val id: String,
        override val label: String,
        val pluginId: String = "",
        val action: String = "",
    ) : ToolbarButtonItem()
}

/**
 * 按 id 解析工具栏按钮。
 */
fun resolveToolbarButtonItem(
    id: String,
    pluginItems: List<ToolbarButtonItem.Plugin> = emptyList(),
): ToolbarButtonItem? =
    ToolbarButton.fromId(id)?.let { ToolbarButtonItem.Builtin(it) }
        ?: pluginItems.find { it.id == id }