package com.kingzcheung.xime.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.BuildConfig
import com.kingzcheung.xime.clipboard.ClipboardManager
import com.kingzcheung.xime.service.HeapReclaim
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.theme.KeyboardThemes
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimplePageScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        content = content,
    )
}

@Composable
private fun SimpleSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun SimpleThemeSettingsScreen(
    onBack: () -> Unit,
    onThemeChanged: () -> Unit,
) {
    val context = LocalContext.current
    var darkMode by remember { mutableIntStateOf(SettingsPreferences.getDarkMode(context)) }
    var currentTheme by remember { mutableStateOf(SettingsPreferences.getKeyboardTheme(context)) }
    var heightDp by remember { mutableFloatStateOf(SettingsPreferences.getKeyboardHeightDp(context).toFloat()) }
    var landscapeFloating by remember { mutableStateOf(SettingsPreferences.isFloatingMode(context, isLandscape = true)) }
    val themes = remember { KeyboardThemes.themes.take(8) }

    SimplePageScaffold(title = "外观与大小", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                SettingsSection(title = "明暗显示") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(2 to "跟随系统", 0 to "浅色", 1 to "深色").forEach { (mode, label) ->
                            FilterChip(
                                selected = darkMode == mode,
                                onClick = {
                                    darkMode = mode
                                    SettingsPreferences.setDarkMode(context, mode)
                                    onThemeChanged()
                                },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            item {
                SettingsSection(title = "键盘配色") {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        themes.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { theme ->
                                    FilterChip(
                                        selected = currentTheme == theme.id,
                                        onClick = {
                                            currentTheme = theme.id
                                            SettingsPreferences.setKeyboardTheme(context, theme.id)
                                            onThemeChanged()
                                        },
                                        label = { Text(theme.name) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                SettingsSection(title = "键盘高度") {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "当前高度：${heightDp.roundToInt()} dp",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "拖动滑块调整键盘占屏幕的高度，适合手大或单手打字时微调。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        Slider(
                            value = heightDp,
                            onValueChange = { heightDp = it },
                            onValueChangeFinished = {
                                SettingsPreferences.setKeyboardHeightDp(context, heightDp.roundToInt())
                            },
                            valueRange = 200f..340f,
                        )
                    }
                }
            }

            item {
                SettingsSection(title = "横屏布局") {
                    SimpleSwitchRow(
                        title = "横屏悬浮键盘",
                        subtitle = "横屏打字时自动切换为可自由拖动的悬浮键盘",
                        checked = landscapeFloating,
                        onCheckedChange = {
                            landscapeFloating = it
                            SettingsPreferences.setFloatingMode(context, it, isLandscape = true)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun SimpleKeyEffectSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var vibration by remember { mutableStateOf(SettingsPreferences.isVibrationEnabled(context)) }
    var sound by remember { mutableStateOf(SettingsPreferences.isSoundEnabled(context)) }
    var popup by remember { mutableStateOf(SettingsPreferences.shouldShowPressBubble(context)) }

    SimplePageScaffold(title = "按键手感", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsSection(title = "反馈设置") {
                    SimpleSwitchRow(
                        title = "按键震动",
                        subtitle = "敲击按键时给出轻微震动反馈（关闭更省电）",
                        checked = vibration,
                        onCheckedChange = {
                            vibration = it
                            SettingsPreferences.setVibrationEnabled(context, it)
                        },
                    )
                    SettingsRowDivider()
                    SimpleSwitchRow(
                        title = "按键音效",
                        subtitle = "敲击按键时播放提示音（关闭更省电）",
                        checked = sound,
                        onCheckedChange = {
                            sound = it
                            SettingsPreferences.setSoundEnabled(context, it)
                        },
                    )
                    SettingsRowDivider()
                    SimpleSwitchRow(
                        title = "按键气泡",
                        subtitle = "按下字母时在手指上方弹出放大提示",
                        checked = popup,
                        onCheckedChange = {
                            popup = it
                            SettingsPreferences.setShowPressBubble(context, it)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun SimpleTypingSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var association by remember { mutableStateOf(SettingsPreferences.isSmartPredictionEnabled(context)) }
    var spaceCommitAssoc by remember { mutableStateOf(SettingsPreferences.isSpaceCommitAssociationEnabled(context)) }

    SimplePageScaffold(title = "打字与联想", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsSection(title = "词组联想") {
                    SimpleSwitchRow(
                        title = "开启词组联想",
                        subtitle = "打完一个词后，候选栏自动推荐接下来可能要打的词",
                        checked = association,
                        onCheckedChange = {
                            association = it
                            SettingsPreferences.setSmartPredictionEnabled(context, it)
                        },
                    )
                    SettingsRowDivider()
                    SimpleSwitchRow(
                        title = "空格选联想词",
                        subtitle = "候选栏显示联想词时，按空格直接上屏第一个推荐词",
                        checked = spaceCommitAssoc,
                        onCheckedChange = {
                            spaceCommitAssoc = it
                            SettingsPreferences.setSpaceCommitAssociationEnabled(context, it)
                        },
                    )
                }
            }
            item {
                SettingsNote(text = "当前为精简 26 键中英文打字模式，内置离线雾凇拼音词库，无需联网即可流畅打字。")
            }
        }
    }
}

@Composable
fun SimpleClipboardSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var maxCount by remember { mutableIntStateOf(SettingsPreferences.getClipboardMaxCount(context) ?: 50) }

    SimplePageScaffold(title = "本地剪贴板", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsSection(title = "保留数量") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(20, 50, 100).forEach { limit ->
                            FilterChip(
                                selected = maxCount == limit,
                                onClick = {
                                    maxCount = limit
                                    SettingsPreferences.setClipboardMaxCount(context, limit)
                                },
                                label = { Text("最多 $limit 条") }
                            )
                        }
                    }
                }
            }
            item {
                SettingsSection(title = "管理记录") {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "剪贴板记录仅保存在本机，不会联网同步，也不会读取短信。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            runCatching { ClipboardManager.getInstance(context).clearClipboard() }
                            Toast.makeText(context, "已清空本地剪贴板历史", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("清空未置顶记录")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SimplePowerMemorySettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var memoryText by remember { mutableStateOf(readCurrentMemoryLabel()) }

    SimplePageScaffold(title = "省电与内存", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsSection(title = "当前状态") {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(text = memoryText, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "已移除语音、手写、OCR、AI 推理和后台同步进程；收起键盘 15 秒后会自动把闲置内存还给系统。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            HeapReclaim.onTrimMemory()
                            Runtime.getRuntime().gc()
                            memoryText = readCurrentMemoryLabel()
                            Toast.makeText(context, "已触发内存回收", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("立即释放闲置内存")
                        }
                    }
                }
            }
        }
    }
}

private fun readCurrentMemoryLabel(): String {
    val runtime = Runtime.getRuntime()
    val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    return "Java 堆占用：约 $usedMb MB"
}

@Composable
fun SimpleAboutScreen(onBack: () -> Unit) {
    SimplePageScaffold(title = "关于", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsSection(title = "CyIME Lite") {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "版本：${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "基于开源 CyIME / Rime 精简定制，专注于离线中英文打字、词组联想与本地剪贴板。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "零网络权限 · 无语音/相机/通讯录/短信权限 · 无 AI 后台进程。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
