package com.kingzcheung.xime.service

import android.app.ActivityManager
import android.content.Context
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.settings.SettingsPreferences
import java.io.File

/**
 * 与打字速度有关的本机状态：各用户词库在磁盘上的体积、智能联想、内存余量。
 * 只记库名、字节数、开关与条目总数，不读取任何词条内容。
 */
internal object InputInventory {
    fun describe(context: Context): String {
        val rime = File(context.filesDir, "rime")
        val stores = rime.listFiles().orEmpty()
            .filter { it.name.endsWith(".userdb") || it.name.contains("userdict", ignoreCase = true) || it.name.endsWith(".userdb.txt") }
            .sortedBy { it.name }
            .joinToString(",") { "${it.name}:${sizeOf(it) / 1024}KB" }
        val memory = ActivityManager.MemoryInfo().also {
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it)
        }
        return "userdata=[$stores] " +
            "prediction=${SettingsPreferences.isSmartPredictionEnabled(context)} " +
            "association_entries=${AssociationManager.getCacheSize()} " +
            "avail_mb=${memory.availMem shr 20} total_mb=${memory.totalMem shr 20} " +
            "threshold_mb=${memory.threshold shr 20} low=${memory.lowMemory}"
    }

    private fun sizeOf(file: File): Long =
        if (file.isDirectory) file.walkTopDown().filter { it.isFile }.sumOf { it.length() } else file.length()
}
