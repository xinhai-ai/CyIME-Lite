package com.kingzcheung.xime.ui.settings

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.association.NotLearningFileException
import com.kingzcheung.xime.association.PersonalLearningData
import com.kingzcheung.xime.clipboard.ClipboardExport
import com.kingzcheung.xime.clipboard.ClipboardExportFormat
import com.kingzcheung.xime.clipboard.ClipboardGroupStore
import com.kingzcheung.xime.clipboard.ClipboardImport
import com.kingzcheung.xime.clipboard.ClipboardManager
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.settings.BackupManager
import com.kingzcheung.xime.settings.CellDictionaryManager
import com.kingzcheung.xime.settings.DictionaryExport
import com.kingzcheung.xime.settings.DictionaryExportSources
import com.kingzcheung.xime.settings.InstalledCellDictionary
import com.kingzcheung.xime.settings.PinyinAnnotation
import com.kingzcheung.xime.settings.SchemaManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class PendingBackupRestore(
    val bytes: ByteArray,
    val summary: BackupManager.BackupSummary,
)

private data class PendingLearningImport(
    val data: PersonalLearningData,
    val fromPlainText: Boolean,
)

@Composable
fun DataBackupScreen(
    onBack: () -> Unit,
    onThemeChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var includePersonal by remember { mutableStateOf(true) }
    var includeClipboardHistory by remember { mutableStateOf(false) }
    var busyMessage by remember { mutableStateOf<String?>(null) }

    var learningStats by remember { mutableStateOf<PersonalLearningData?>(null) }
    var clipboardCount by remember { mutableIntStateOf(0) }
    var localDictCount by remember { mutableIntStateOf(0) }
    var statsRefreshKey by remember { mutableIntStateOf(0) }

    // 对话框状态
    var pendingRestore by remember { mutableStateOf<PendingBackupRestore?>(null) }
    var showDictExportPicker by remember { mutableStateOf(false) }
    var pendingDictExportFormat by remember { mutableStateOf<DictionaryExport.Format?>(null) }
    var newlyImportedDict by remember { mutableStateOf<InstalledCellDictionary?>(null) }
    var pendingLearningImport by remember { mutableStateOf<PendingLearningImport?>(null) }
    var showClipboardExportPicker by remember { mutableStateOf(false) }
    var pendingClipboardExportFormat by remember { mutableStateOf<ClipboardExportFormat?>(null) }

    fun toast(msg: String, long: Boolean = false) {
        Toast.makeText(context, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(statsRefreshKey) {
        val (learning, clips, localDicts) = withContext(Dispatchers.IO) {
            val l = runCatching { AssociationManager.learningData(context) }.getOrNull()
            val c = runCatching { ClipboardManager.getInstance(context).exportItems().size }.getOrDefault(0)
            val d = runCatching {
                CellDictionaryManager.store(context).read().installed.count { !it.id.startsWith("builtin_") }
            }.getOrDefault(0)
            Triple(l, c, d)
        }
        learningStats = learning
        clipboardCount = clips
        localDictCount = localDicts
    }

    // 1. 导出完整备份 (.zip)
    val exportFullBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在打包备份数据…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                BackupManager.exportTo(context, uri, includePersonal, includeClipboardHistory)
            }
            busyMessage = null
            result.onSuccess { count ->
                toast("完整备份已导出（含设置与 $count 个数据文件）")
            }.onFailure { err ->
                toast("导出失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    // 2. 选择备份包恢复 (.zip)
    val importFullBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在校验备份文件…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                BackupManager.readBackup(context, uri).map { bytes ->
                    PendingBackupRestore(bytes, BackupManager.inspectBackup(bytes))
                }
            }
            busyMessage = null
            result.onSuccess { pendingRestore = it }
                .onFailure { err ->
                    toast("无法读取备份：${err.message ?: err.javaClass.simpleName}", long = true)
                }
        }
    }

    // 3. 导出个人自造词（按格式区分 MIME，避免系统自动乱加后缀）
    fun handleDictExport(uri: Uri?) {
        val format = pendingDictExportFormat
        pendingDictExportFormat = null
        if (uri == null || format == null) return
        busyMessage = "正在导出个人自造词（${format.label}）…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val words = DictionaryExportSources.userWords(context)
                    require(words.isNotEmpty()) { "目前还没有可导出的个人自造词" }
                    val exported = DictionaryExport.write(format, "CyIME 个人词库", words)
                    require(exported.written > 0) { "没有符合该格式的词条可导出" }
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入所选位置")
                    out.use { it.write(exported.bytes) }
                    exported
                }
            }
            busyMessage = null
            result.onSuccess { res ->
                val skipNote = if (res.skipped > 0) "，跳过 ${res.skipped} 条不兼容词条" else ""
                toast("已导出 ${res.written} 个个人词条$skipNote", long = true)
            }.onFailure { err ->
                toast("导出失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    val exportDictJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
        onResult = ::handleDictExport,
    )
    val exportDictZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
        onResult = ::handleDictExport,
    )
    val exportDictBinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
        onResult = ::handleDictExport,
    )

    // 4. 导入外部词库 (.scel / .dict.yaml / .txt / .json / .zip / .dctx)
    val importExternalDictLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在解析并导入词库…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val store = CellDictionaryManager.store(context)
                    val annotator = PinyinAnnotation.fromRimeDir(SchemaManager.getRimeDir(context))
                    val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
                    val installed = stream.use { store.installFile(it, annotator) }
                    store.select(installed.id, true)
                    installed
                }
            }
            busyMessage = null
            result.onSuccess { entry ->
                statsRefreshKey++
                newlyImportedDict = entry
            }.onFailure { err ->
                toast("词库导入失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    // 5. 导出联想学习 (.json)
    val exportLearningLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在导出联想学习数据…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    AssociationManager.flushLearning()
                    val data = AssociationManager.learningData(context)
                    require(data.uniqueSequences > 0 || data.continuations.isNotEmpty()) {
                        "当前还没有可导出的联想学习数据"
                    }
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入所选位置")
                    out.use { it.write(data.encodeForEditing().toByteArray(Charsets.UTF_8)) }
                    data
                }
            }
            busyMessage = null
            result.onSuccess { data ->
                toast("已导出 ${data.uniqueSequences} 条联想搭配")
            }.onFailure { err ->
                toast("导出失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    // 6. 导入联想学习 (.json 或纯文本语料)
    val importLearningLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在解析学习文件…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = readBoundedUri(context.contentResolver.openInputStream(uri), PersonalLearningData.MAX_BYTES)
                    val text = PersonalLearningData.textOf(bytes)
                        ?: error("不支持的二进制文件，请选择学习 JSON 或纯文本文件")
                    try {
                        PendingLearningImport(PersonalLearningData.decode(text), fromPlainText = false)
                    } catch (_: NotLearningFileException) {
                        val learned = PersonalLearningData.fromText(text)
                        require(learned.uniqueSequences > 0) { "文件中没有提取到有效词组搭配" }
                        PendingLearningImport(learned, fromPlainText = true)
                    } catch (e: org.json.JSONException) {
                        val learned = PersonalLearningData.fromText(text)
                        require(learned.uniqueSequences > 0) { "文件格式无效：${e.message}" }
                        PendingLearningImport(learned, fromPlainText = true)
                    }
                }
            }
            busyMessage = null
            result.onSuccess { pendingLearningImport = it }
                .onFailure { err ->
                    toast("读取失败：${err.message ?: err.javaClass.simpleName}", long = true)
                }
        }
    }

    // 7. 导出剪贴板
    fun handleClipboardExport(uri: Uri?) {
        val format = pendingClipboardExportFormat
        pendingClipboardExportFormat = null
        if (uri == null || format == null) return
        busyMessage = "正在导出剪贴板…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val all = ClipboardManager.getInstance(context).exportItems()
                    val ordered = ClipboardExport.order(all, includePinned = true)
                    require(ordered.isNotEmpty()) { "剪贴板里没有可导出的非敏感文字记录" }
                    val groups = ClipboardGroupStore.getInstance(context).state.value
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入所选位置")
                    out.use { stream ->
                        OutputStreamWriter(stream, Charsets.UTF_8).use { writer ->
                            ClipboardExport.write(ordered, format, writer, System.currentTimeMillis()) { item ->
                                groups.groupOf("text:${item.id}")?.name
                            }
                        }
                    }
                    ordered.size
                }
            }
            busyMessage = null
            result.onSuccess { count ->
                toast("已导出 $count 条剪贴板记录")
            }.onFailure { err ->
                toast("导出失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    val exportClipboardJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
        onResult = ::handleClipboardExport,
    )
    val exportClipboardBinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
        onResult = ::handleClipboardExport,
    )

    // 8. 导入剪贴板 (.json / .md / .txt)
    val importClipboardLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "正在导入剪贴板…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = readBoundedUri(context.contentResolver.openInputStream(uri), ClipboardImport.MAX_FILE_BYTES)
                    val text = bytes.toString(Charsets.UTF_8)
                    val clips = ClipboardImport.parse(text)
                    ClipboardManager.getInstance(context).importItems(clips)
                }
            }
            busyMessage = null
            result.onSuccess { res ->
                statsRefreshKey++
                toast(res.message, long = true)
            }.onFailure { err ->
                toast("导入失败：${err.message ?: err.javaClass.simpleName}", long = true)
            }
        }
    }

    val isBusy = busyMessage != null

    SimplePageScaffold(title = "备份与导入导出", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (busyMessage != null) {
                item(key = "busy-banner") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = busyMessage.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }

            // 区块一：完整备份与恢复
            item(key = "full-backup") {
                SettingsSection(title = "完整备份与恢复（推荐）") {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
                    ) {
                        Text(
                            text = "一键打包全部离线数据到单个 .zip 文件，换机或重装后可完整还原；恢复采用原子事务，校验失败自动回滚。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SimpleSwitchRow(
                        title = "包含个人词库与使用习惯",
                        subtitle = "自造词、调频记录、候选置顶/屏蔽、英文记忆、联想学习",
                        checked = includePersonal,
                        onCheckedChange = { includePersonal = it },
                    )
                    SettingsRowDivider()
                    SimpleSwitchRow(
                        title = "包含全部剪贴板历史",
                        subtitle = "关闭时仅备份固定与分组内容；密码等敏感记录永不导出",
                        checked = includeClipboardHistory,
                        onCheckedChange = { includeClipboardHistory = it },
                    )
                    SettingsRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                                exportFullBackupLauncher.launch("CyIME-Lite-backup-$stamp.zip")
                            },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("导出完整备份")
                        }
                        OutlinedButton(
                            onClick = {
                                importFullBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("从备份恢复")
                        }
                    }
                }
            }

            // 区块二：个人词库与外部词库
            item(key = "personal-dict") {
                SettingsSection(title = "个人词库与外部词库") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "可单独导出平时积累的个人自造词（支持 Rime、CyIME、TXT、搜狗、QQ、百度、Gboard），" +
                                "或导入外部词库（.scel / .dict.yaml / .txt / .json / .zip / .dctx）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (localDictCount > 0) {
                            Text(
                                text = "已导入本地外部词库：$localDictCount 个（可在「词库管理」中开关或删除）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { showDictExportPicker = true },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导出个人自造词")
                            }
                            OutlinedButton(
                                onClick = { importExternalDictLauncher.launch(arrayOf("*/*")) },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导入外部词库")
                            }
                        }
                    }
                }
            }

            // 区块三：离线联想学习数据
            item(key = "learning-data") {
                SettingsSection(title = "离线联想学习数据") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val statsText = learningStats?.let { data ->
                            if (data.uniqueSequences == 0 && data.continuations.isEmpty()) {
                                "当前暂无个人联想学习记录。"
                            } else {
                                "已学习：二元搭配 ${data.bigrams.size} 条 · 三元搭配 ${data.trigrams.size} 条 · 累计观察 ${data.observations} 次"
                            }
                        } ?: "正在读取联想学习统计…"
                        Text(
                            text = statsText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "支持导出为可读 JSON 备份或编辑；导入时既支持学习 JSON，也支持喂入纯文本语料（.txt / .md）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
                                    exportLearningLauncher.launch("CyIME-learning-$stamp.json")
                                },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导出联想学习")
                            }
                            OutlinedButton(
                                onClick = { importLearningLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导入联想学习")
                            }
                        }
                    }
                }
            }

            // 区块四：本地剪贴板数据
            item(key = "clipboard-data") {
                SettingsSection(title = "本地剪贴板数据") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "当前可导出的非敏感文字记录：$clipboardCount 条。JSON 与 Markdown 格式保留固定状态和分组信息；导入时自动去重。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { showClipboardExportPicker = true },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导出剪贴板")
                            }
                            OutlinedButton(
                                onClick = { importClipboardLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("导入剪贴板")
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- 对话框 1：确认恢复完整备份 ----
    pendingRestore?.let { pending ->
        val s = pending.summary
        val timeText = if (s.createdAt > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(s.createdAt))
        } else "未知时间"
        val items = buildList {
            if (s.hasSettings) add("• 应用设置与主题配置")
            if (s.hasPersonalDict) add("• 个人自造词与调频词库")
            if (s.hasPinsOrHidden) add("• 候选置顶与屏蔽偏好")
            if (s.hasEnglishMemory) add("• 英文手打记忆与降权列表")
            if (s.hasLearningData) add("• 离线联想学习数据")
            if (s.hasCellDicts) add("• 自定义导入的细胞词库")
            if (s.clipboardCount > 0) add("• 剪贴板记录 ${s.clipboardCount} 条（合并导入）")
        }
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("确认恢复备份？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "版本：${s.versionName.ifBlank { "未知" }} · 备份时间：$timeText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("将恢复以下内容：", style = MaterialTheme.typography.labelLarge)
                    items.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "注意：恢复会覆盖当前对应的设置与个人词库，并在完成后自动重新部署 Rime。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val bytes = pending.bytes
                    pendingRestore = null
                    busyMessage = "正在恢复备份并重新部署词库…"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            BackupManager.importBackup(context, bytes)
                        }
                        busyMessage = null
                        result.onSuccess {
                            onThemeChanged()
                            statsRefreshKey++
                            toast("备份恢复完成，所有设置与词库已生效", long = true)
                        }.onFailure { err ->
                            toast("恢复失败：${err.message ?: err.javaClass.simpleName}", long = true)
                        }
                    }
                }) {
                    Text("确认恢复")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) { Text("取消") }
            },
        )
    }

    // ---- 对话框 2：选择个人自造词导出格式 ----
    if (showDictExportPicker) {
        AlertDialog(
            onDismissRequest = { showDictExportPicker = false },
            title = { Text("选择导出格式") },
            text = {
                Column {
                    DictionaryExport.Format.entries.forEachIndexed { idx, fmt ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showDictExportPicker = false
                                    pendingDictExportFormat = fmt
                                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
                                    val fileName = "CyIME-个人词库-$stamp.${fmt.extension}"
                                    when (fmt) {
                                        DictionaryExport.Format.CYIME -> exportDictJsonLauncher.launch(fileName)
                                        DictionaryExport.Format.GBOARD -> exportDictZipLauncher.launch(fileName)
                                        else -> exportDictBinLauncher.launch(fileName)
                                    }
                                }
                                .padding(vertical = 10.dp),
                        ) {
                            Text(fmt.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                fmt.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (idx < DictionaryExport.Format.entries.lastIndex) HorizontalDivider()
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showDictExportPicker = false }) { Text("取消") }
            },
        )
    }

    // ---- 对话框 3：外部词库导入完成后立即应用 ----
    newlyImportedDict?.let { dict ->
        AlertDialog(
            onDismissRequest = { newlyImportedDict = null },
            title = { Text("词库已导入") },
            text = {
                val detail = buildString {
                    append("「${dict.name}」已导入并勾选启用，共解析 ${dict.count} 个词条")
                    if (dict.english > 0) append("、${dict.english} 个英文词")
                    if (dict.skipped > 0) append("（跳过 ${dict.skipped} 行）")
                    append("。\n\n是否现在重新编译词库使其立即生效？")
                }
                Text(detail)
            },
            confirmButton = {
                Button(onClick = {
                    newlyImportedDict = null
                    busyMessage = "正在重新编译词库…"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { RimeConfigHelper.applyCellDictionaries(context) }
                        }
                        busyMessage = null
                        result.onSuccess {
                            toast("词库已编译并生效")
                        }.onFailure { err ->
                            toast("编译失败：${err.message ?: err.javaClass.simpleName}", long = true)
                        }
                    }
                }) {
                    Text("立即编译生效")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    newlyImportedDict = null
                    toast("已加入待应用列表，可稍后在「词库管理」中统一编译")
                }) {
                    Text("稍后应用")
                }
            },
        )
    }

    // ---- 对话框 4：导入联想学习（合并 / 覆盖） ----
    pendingLearningImport?.let { pending ->
        val d = pending.data
        AlertDialog(
            onDismissRequest = { pendingLearningImport = null },
            title = { Text(if (pending.fromPlainText) "从文本语料学习" else "导入联想学习数据") },
            text = {
                Text(
                    buildString {
                        append("解析成功：二元搭配 ${d.bigrams.size} 条，三元搭配 ${d.trigrams.size} 条")
                        if (d.continuations.isNotEmpty()) append("，自定义续写 ${d.continuations.size} 条")
                        append("。\n\n")
                        if (pending.fromPlainText) {
                            append("将把语料中的常用搭配合并进现有学习记录，不会覆盖已有习惯。")
                        } else {
                            append("「合并导入」会保留当前学习并取较高词频；「覆盖导入」会完全替换当前联想学习记录。")
                        }
                    }
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingLearningImport = null
                    busyMessage = "正在合并联想学习数据…"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { AssociationManager.importLearningData(context, d, merge = true) }
                        }
                        busyMessage = null
                        result.onSuccess {
                            statsRefreshKey++
                            toast("已合并 ${d.uniqueSequences} 条联想搭配")
                        }.onFailure { err ->
                            toast("导入失败：${err.message ?: err.javaClass.simpleName}", long = true)
                        }
                    }
                }) {
                    Text("合并导入")
                }
            },
            dismissButton = {
                Row {
                    if (!pending.fromPlainText) {
                        TextButton(onClick = {
                            pendingLearningImport = null
                            busyMessage = "正在覆盖联想学习数据…"
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { AssociationManager.importLearningData(context, d, merge = false) }
                                }
                                busyMessage = null
                                result.onSuccess {
                                    statsRefreshKey++
                                    toast("已覆盖为 ${d.uniqueSequences} 条联想搭配")
                                }.onFailure { err ->
                                    toast("导入失败：${err.message ?: err.javaClass.simpleName}", long = true)
                                }
                            }
                        }) {
                            Text("覆盖导入", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { pendingLearningImport = null }) { Text("取消") }
                }
            },
        )
    }

    // ---- 对话框 5：选择剪贴板导出格式 ----
    if (showClipboardExportPicker) {
        AlertDialog(
            onDismissRequest = { showClipboardExportPicker = false },
            title = { Text("选择剪贴板导出格式") },
            text = {
                Column {
                    val formats = listOf(
                        ClipboardExportFormat.JSON to "完整保留固定、分组、编码与时间，推荐用于备份恢复",
                        ClipboardExportFormat.MD to "人类可读的 Markdown 文档，也支持再次导入",
                        ClipboardExportFormat.TXT to "纯文本导出，每条用分隔线隔开",
                    )
                    formats.forEachIndexed { idx, (fmt, desc) ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showClipboardExportPicker = false
                                    pendingClipboardExportFormat = fmt
                                    val name = ClipboardExport.fileName(fmt, System.currentTimeMillis())
                                    if (fmt == ClipboardExportFormat.JSON) exportClipboardJsonLauncher.launch(name)
                                    else exportClipboardBinLauncher.launch(name)
                                }
                                .padding(vertical = 10.dp),
                        ) {
                            Text(fmt.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                desc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (idx < formats.lastIndex) HorizontalDivider()
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showClipboardExportPicker = false }) { Text("取消") }
            },
        )
    }
}

private fun readBoundedUri(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
    val input = stream ?: error("无法读取所选文件")
    return input.use {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = it.read(chunk)
            if (read < 0) break
            total += read
            require(total <= maxBytes) { "文件过大（超过 ${maxBytes / (1024 * 1024)} MB）" }
            out.write(chunk, 0, read)
        }
        out.toByteArray()
    }
}
