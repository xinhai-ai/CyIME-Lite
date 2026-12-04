package com.kingzcheung.xime.ui.settings

import android.widget.Toast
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.cloud.CloudCallLogEntry
import com.kingzcheung.xime.cloud.CloudCandidateClient
import com.kingzcheung.xime.cloud.CloudImeConfig
import com.kingzcheung.xime.cloud.CloudImeSettings
import com.kingzcheung.xime.cloud.CloudModelMode
import com.kingzcheung.xime.cloud.CloudNetworkStats
import com.kingzcheung.xime.cloud.CloudProvider
import com.kingzcheung.xime.cloud.CloudWebSocketClient
import com.kingzcheung.xime.cloud.WsConnStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun CloudImeSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(CloudImeConfig.load(context)) }
    val stats by CloudNetworkStats.state.collectAsState()
    val wsStatus by CloudWebSocketClient.status.collectAsState()
    var testing by remember { mutableStateOf(false) }
    var testResultText by remember { mutableStateOf<String?>(null) }

    fun update(next: CloudImeSettings) {
        if (next.provider != settings.provider || next.httpUrl != settings.httpUrl || next.httpToken != settings.httpToken) {
            CloudWebSocketClient.disconnect()
        }
        settings = next
        CloudImeConfig.save(context, next)
        CloudCandidateClient.resetBackoff()
    }

    SimplePageScaffold(title = "云端增强（含章·通变 / 知意）", onBack = onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "mode") {
                SettingsSection(title = "推理模式（按需切换）") {
                    CloudModelMode.entries.forEachIndexed { idx, mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { update(settings.copy(mode = mode)) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = settings.mode == mode,
                                onClick = { update(settings.copy(mode = mode)) },
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(mode.label, style = MaterialTheme.typography.bodyLarge)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    mode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (idx < CloudModelMode.entries.lastIndex) SettingsRowDivider()
                    }
                }
            }

            item(key = "stats") {
                SettingsSection(title = "联网统计") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val hasLatency = stats.inferSuccess > 0L
                        fun fmtMs(v: Long): String = if (hasLatency) "$v ms" else "—"

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CloudStatTile(
                                label = "总请求数",
                                value = stats.totalRequests.toString(),
                                modifier = Modifier.weight(1f),
                            )
                            CloudStatTile(
                                label = "平均延迟",
                                value = fmtMs(stats.avgLatencyMs),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CloudStatTile(
                                label = "P95 延迟",
                                value = fmtMs(stats.p95LatencyMs),
                                modifier = Modifier.weight(1f),
                            )
                            CloudStatTile(
                                label = "P99 延迟",
                                value = fmtMs(stats.p99LatencyMs),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val detail = buildString {
                                append("推理成功 ${stats.inferSuccess} · 失败 ${stats.inferFailed} · 预热 ${stats.warmupRequests}")
                                if (stats.avgServerMs > 0L) {
                                    append("\n云端推理均值 ${stats.avgServerMs} ms（P95/P99 基于最近 ${stats.sampleCount} 次）")
                                }
                                if (stats.lastError.isNotBlank()) {
                                    append("\n最近错误：${stats.lastError}")
                                }
                            }
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    CloudNetworkStats.reset(context)
                                    Toast.makeText(context, "已重置联网统计", Toast.LENGTH_SHORT).show()
                                },
                                enabled = stats.totalRequests > 0L,
                            ) {
                                Text("重置")
                            }
                        }
                    }
                }
            }

            item(key = "provider") {
                SettingsSection(title = "私有云端服务配置") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = settings.provider == CloudProvider.WEBSOCKET,
                                onClick = { update(settings.copy(provider = CloudProvider.WEBSOCKET)) },
                                label = { Text("WebSocket") },
                            )
                            FilterChip(
                                selected = settings.provider == CloudProvider.HUAWEI_FG,
                                onClick = { update(settings.copy(provider = CloudProvider.HUAWEI_FG)) },
                                label = { Text("华为云 FG") },
                            )
                            FilterChip(
                                selected = settings.provider == CloudProvider.GENERIC_HTTP,
                                onClick = { update(settings.copy(provider = CloudProvider.GENERIC_HTTP)) },
                                label = { Text("通用 HTTP") },
                            )
                        }

                        if (settings.provider == CloudProvider.HUAWEI_FG) {
                            Text(
                                text = "直调 FunctionGraph 原生 invocations 接口（免域名、免备案、免 APIG），建议使用仅授予 functiongraph:function:invoke 权限的 IAM 子账号 AK/SK。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = settings.huaweiRegion,
                                onValueChange = { update(settings.copy(huaweiRegion = it)) },
                                label = { Text("区域 Region（如 cn-north-4 / cn-east-3）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.huaweiProjectId,
                                onValueChange = { update(settings.copy(huaweiProjectId = it)) },
                                label = { Text("项目 ID（Project ID）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.huaweiFunctionUrn,
                                onValueChange = { update(settings.copy(huaweiFunctionUrn = it)) },
                                label = { Text("函数 URN（urn:fss:...:latest）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.huaweiAk,
                                onValueChange = { update(settings.copy(huaweiAk = it)) },
                                label = { Text("Access Key (AK)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.huaweiSk,
                                onValueChange = { update(settings.copy(huaweiSk = it)) },
                                label = { Text("Secret Key (SK)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else if (settings.provider == CloudProvider.WEBSOCKET) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "唤出键盘自动建立异步多路复用 WSS 长连接（0 冷启动，适用于自建服务器 + Cloudflare Tunnel）。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = "长连接状态：${wsStatus.label}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = when (wsStatus) {
                                    WsConnStatus.CONNECTED -> MaterialTheme.colorScheme.primary
                                    WsConnStatus.ERROR -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            OutlinedTextField(
                                value = settings.httpUrl,
                                onValueChange = { update(settings.copy(httpUrl = it)) },
                                label = { Text("WebSocket 地址（wss://.../ws）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.httpToken,
                                onValueChange = { update(settings.copy(httpToken = it)) },
                                label = { Text("Bearer Token（鉴权密钥）") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text(
                                text = "适用于阿里云 FC 3.0 默认域名（*.fcapp.run）或自建 cyime_cloud_server HTTP 接口。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = settings.httpUrl,
                                onValueChange = { update(settings.copy(httpUrl = it)) },
                                label = { Text("服务端 URL（https://...）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = settings.httpToken,
                                onValueChange = { update(settings.copy(httpToken = it)) },
                                label = { Text("Bearer Token（可选）") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            item(key = "privacy") {
                SettingsSection(title = "隐私与触发策略") {
                    SimpleSwitchRow(
                        title = "发送光标前文（最多 32 字）",
                        subtitle = "仅「知意」与「双模型联合」用来结合语境消歧；密码/验证码/无痕模式永远硬性拦截不发送",
                        checked = settings.sendContext,
                        onCheckedChange = { update(settings.copy(sendContext = it)) },
                    )
                    SettingsRowDivider()
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "弹起键盘时会自动异步预热云函数，隐藏冷启动；云端结果以「☁」标记插在第 2 候选位，不抢占第 1 候选。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Button(
                                onClick = {
                                    if (testing) return@Button
                                    val testSettings = if (settings.mode == CloudModelMode.OFF) {
                                        settings.copy(mode = CloudModelMode.BOTH)
                                    } else settings
                                    if (!testSettings.isConfigured) {
                                        Toast.makeText(context, "请先填完上面的服务端连接参数", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    testing = true
                                    testResultText = null
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            CloudCandidateClient.infer(
                                                settings = testSettings,
                                                pinyin = if (testSettings.mode == CloudModelMode.ZHIYI) "jiekou" else "woxiangxuehaorust",
                                                preedit = if (testSettings.mode == CloudModelMode.ZHIYI) "jie kou" else "wo xiang xue hao rust",
                                                contextBefore = if (testSettings.mode == CloudModelMode.ZHIYI) "后端已经写好了这个HTTP" else "最近想转系统编程，",
                                                localCandidates = if (testSettings.mode == CloudModelMode.ZHIYI) {
                                                    listOf("借口", "接口", "街口")
                                                } else {
                                                    listOf("我想学好如斯", "我想学好入司")
                                                },
                                                ignoreBackoff = true,
                                                readTimeoutMs = 8000,
                                            )
                                        }
                                        testing = false
                                        testResultText = if (res.ok) {
                                            "连接成功（总耗时 ${res.roundTripMs} ms，服务端推理 ${res.serverElapsedMs} ms）\n" +
                                                "推荐结果：${res.best.ifBlank { "无" }}"
                                        } else {
                                            "连接失败（${res.roundTripMs} ms）：${res.error}"
                                        }
                                    }
                                },
                                enabled = !testing,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (testing) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("测试中…")
                                } else {
                                    Text("测试连接与延迟")
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    update(CloudImeSettings())
                                    testResultText = null
                                    Toast.makeText(context, "已清空云端配置", Toast.LENGTH_SHORT).show()
                                },
                                enabled = !testing,
                            ) {
                                Text("清空")
                            }
                        }
                        testResultText?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (msg.startsWith("连接成功")) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            item(key = "recent_logs") {
                SettingsSection(title = "最近 10 次调用记录") {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (stats.recentLogs.isEmpty()) "暂无调用记录" else "最新在前，共 ${stats.recentLogs.size} 条",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    CloudNetworkStats.clearLogs(context)
                                    Toast.makeText(context, "已清空调用记录", Toast.LENGTH_SHORT).show()
                                },
                                enabled = stats.recentLogs.isNotEmpty(),
                            ) {
                                Text("清空记录")
                            }
                        }
                        stats.recentLogs.forEach { entry ->
                            CloudCallLogCard(entry = entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudCallLogCard(entry: CloudCallLogEntry) {
    val timeText = remember(entry.timestampMs) {
        if (entry.timestampMs <= 0L) "--:--:--"
        else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(entry.timestampMs))
    }
    val modeLabel = when {
        entry.op == "warmup" -> "预热(${entry.mode.ifBlank { "-" }})"
        entry.mode == "tongbian" -> "通变"
        entry.mode == "zhiyi" -> "知意"
        entry.mode == "both" -> "双模型"
        else -> entry.mode.ifBlank { entry.op }
    }
    val statusText = if (entry.ok) "成功" else "失败"
    val latencyText = buildString {
        append("${entry.roundTripMs} ms")
        if (entry.serverElapsedMs > 0L) append("（云端 ${entry.serverElapsedMs} ms）")
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$timeText · $modeLabel · $statusText",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (entry.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                Text(
                    text = latencyText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (entry.op == "infer") {
                val reqLine = buildString {
                    append("请求：${entry.pinyin}")
                    if (entry.preedit.isNotBlank() && entry.preedit != entry.pinyin) {
                        append(" (${entry.preedit})")
                    }
                    if (entry.context.isNotBlank()) {
                        append(" | 前文「${entry.context}」")
                    }
                    if (entry.localCandidates.isNotEmpty()) {
                        append(" | 本地: ${entry.localCandidates.joinToString("/")}")
                    }
                }
                Text(
                    text = reqLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val respLine = if (entry.ok) {
                if (entry.op == "warmup") {
                    "返回：实例预热完成"
                } else {
                    buildString {
                        append("返回：推荐「${entry.best.ifBlank { "无" }}」")
                        if (entry.generated.isNotEmpty()) {
                            append(" | 通变: ${entry.generated.joinToString("/")}")
                        }
                        if (entry.reranked.isNotEmpty()) {
                            append(" | 重排: ${entry.reranked.joinToString("/")}")
                        }
                    }
                }
            } else {
                "错误：${entry.error.ifBlank { "未知错误" }}"
            }
            Text(
                text = respLine,
                style = MaterialTheme.typography.bodySmall,
                color = if (entry.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun CloudStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
