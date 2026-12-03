package com.kingzcheung.xime.settings

import android.content.Context
import com.kingzcheung.xime.rime.RimeEngine
import java.io.File
import java.io.IOException

object CellDictionaryManager {
    fun store(context: Context) = CellDictionaryStore(File(context.filesDir, "cell-dictionaries"))

    suspend fun download(offer: CellDictionaryOffer): ByteArray {
        throw IOException("离线精简版不支持在线下载，请下载词库文件后本地导入")
    }

    private fun bundledUpdates(context: Context): CellWordUpdates = context.assets.open(CellWordUpdates.ASSET).use {
        CellWordUpdates.parse(ScelDictionary.readBounded(it, CellWordUpdates.MAX_BYTES))
    }

    /** Runs only when requested in settings. Offline build does not perform network checks. */
    suspend fun checkWordUpdates(context: Context): Boolean = false

    /** Copy bundled dictionaries into the store before the applied set is prepared for Rime. */
    fun syncBuiltins(context: Context) {
        val store = store(context)
        CellDictionaryCatalog.builtins.forEach { builtin ->
            // The packager can leave a built-in dictionary out of an APK; skip it instead of failing deployment.
            val stream = try { context.assets.open(builtin.asset) } catch (_: java.io.FileNotFoundException) { return@forEach }
            val text = stream.bufferedReader().use { it.readText() }
            val english = try {
                context.assets.open(builtin.englishAsset).bufferedReader().use { it.readLines() }.filter { it.isNotBlank() }
            } catch (_: java.io.FileNotFoundException) { emptyList() }
            store.installBuiltin(builtin, text, english)
        }
    }

    fun prepare(context: Context, ids: Set<String> = store(context).read().applied,
        english: Boolean = store(context).read().appliedEnglish, wordRevision: Int? = null): List<CellDictionaryRime.Binding> {
        val store = store(context)
        val bundled = runCatching { bundledUpdates(context) }.getOrDefault(CellWordUpdates.empty)
        // Main dictionary words apply with or without cell dictionaries (CellWordUpdates.main).
        val updates = if (wordRevision != null) store.wordUpdates(wordRevision, bundled)
        else runCatching { store.wordUpdates(store.read().appliedWordRevision, bundled) }.getOrDefault(bundled)
        return CellDictionaryRime.prepare(SchemaManager.getRimeDir(context), store,
            SchemaManager.discoverSchemas(context), ids, english, updates)
    }

    /** Native deployment can report success even when an optional pack failed to compile. */
    fun verify(context: Context, bindings: List<CellDictionaryRime.Binding>): Boolean {
        val enabled = SchemaManager.getEnabledSchemas(context).toSet()
        val engine = RimeEngine.getInstance()
        return bindings.filter { it.schemaId in enabled }.all {
            val table = File(SchemaManager.getRimeDir(context), "build/${it.pack}.table.bin")
            val source = File(SchemaManager.getRimeDir(context), "${it.pack}.dict.yaml")
            it.pack in engine.getSchemaPacks(it.schemaId) && table.isFile && table.length() > 64 &&
                table.lastModified() >= source.lastModified() &&
                table.inputStream().use { input ->
                    val head = ByteArray(12)
                    input.read(head) == head.size && head.toString(Charsets.US_ASCII).startsWith("Rime::Table/")
                }
        }
    }
}
