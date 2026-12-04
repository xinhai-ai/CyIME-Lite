package com.kingzcheung.xime.ui.settings

import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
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
import androidx.compose.material.icons.twotone.BatterySaver
import androidx.compose.material.icons.twotone.Cloud
import androidx.compose.material.icons.twotone.ContentPaste
import androidx.compose.material.icons.twotone.ImportExport
import androidx.compose.material.icons.twotone.Info
import androidx.compose.material.icons.twotone.Keyboard
import androidx.compose.material.icons.twotone.MenuBook
import androidx.compose.material.icons.twotone.Palette
import androidx.compose.material.icons.twotone.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsMainContent(
    onNavigateToTheme: () -> Unit,
    onNavigateToKeyEffect: () -> Unit,
    onNavigateToTyping: () -> Unit,
    onNavigateToDictionary: () -> Unit,
    onNavigateToClipboard: () -> Unit,
    onNavigateToCloudIme: () -> Unit,
    onNavigateToBackup: () -> Unit,
    onNavigateToPowerMemory: () -> Unit,
    onNavigateToAbout: () -> Unit,
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(isCyimeEnabled(context)) }
    var selected by remember { mutableStateOf(isCyimeSelected(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                enabled = isCyimeEnabled(context)
                selected = isCyimeSelected(context)
                delay(1000)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("输入法设置") })
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 仅在未启用或未设为默认输入法时，显示简洁的引导卡片
            if (!enabled || !selected) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = if (!enabled) "第一步：在系统中开启输入法" else "第二步：切换为当前输入法",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = if (!enabled)
                                    "去系统设置打开开关后，就可以在打字时选用它。"
                                else
                                    "已经在系统里开启了，点下面按钮切换到它就能开始打字。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!enabled) {
                                    Button(onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                                        }
                                    }) {
                                        Text("去开启")
                                    }
                                } else {
                                    Button(onClick = {
                                        val imm = context.getSystemService(InputMethodManager::class.java)
                                        imm?.showInputMethodPicker()
                                    }) {
                                        Text("切换输入法")
                                    }
                                }
                                OutlinedButton(onClick = {
                                    enabled = isCyimeEnabled(context)
                                    selected = isCyimeSelected(context)
                                }) {
                                    Text("刷新状态")
                                }
                            }
                        }
                    }
                }
            }

            item {
                SettingsSection(title = "常用设置") {
                    SettingsItem(
                        title = "外观与大小",
                        subtitle = "深色模式、配色主题和键盘高度",
                        icon = Icons.TwoTone.Palette,
                        onClick = onNavigateToTheme,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "按键手感",
                        subtitle = "按键震动、按键音和气泡提示",
                        icon = Icons.TwoTone.Vibration,
                        onClick = onNavigateToKeyEffect,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "打字与联想",
                        subtitle = "词组联想与空格上屏习惯",
                        icon = Icons.TwoTone.Keyboard,
                        onClick = onNavigateToTyping,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "词库管理",
                        subtitle = "动态开关扩展词库、腾讯大词库与细胞词库",
                        icon = Icons.TwoTone.MenuBook,
                        onClick = onNavigateToDictionary,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "本地剪贴板",
                        subtitle = "纯离线保存复制记录，不联网上传",
                        icon = Icons.TwoTone.ContentPaste,
                        onClick = onNavigateToClipboard,
                    )
                }
            }

            item {
                SettingsSection(title = "其他") {
                    SettingsItem(
                        title = "云端增强（通变 / 知意）",
                        subtitle = "可选连接私有云函数，异步整句生成与前文消歧",
                        icon = Icons.TwoTone.Cloud,
                        onClick = onNavigateToCloudIme,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "备份与导入导出",
                        subtitle = "导入导出设置、个人词库、联想学习与剪贴板",
                        icon = Icons.TwoTone.ImportExport,
                        onClick = onNavigateToBackup,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "省电与内存",
                        subtitle = "查看内存占用，手动释放缓存",
                        icon = Icons.TwoTone.BatterySaver,
                        onClick = onNavigateToPowerMemory,
                    )
                    SettingsRowDivider()
                    SettingsItem(
                        title = "关于",
                        subtitle = "纯离线轻量打字版，无 AI 与多余权限",
                        icon = Icons.TwoTone.Info,
                        onClick = onNavigateToAbout,
                    )
                }
            }
        }
    }
}
