package com.kingzcheung.xime.ui.settings

import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.delay

@Composable
fun SetupWizardScreen(
    visible: Boolean = true,
    onNavigateToSchemaSettings: () -> Unit = {},
    onCompleted: () -> Unit,
) {
    if (!visible) return
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(isCyimeEnabled(context)) }
    var selected by remember { mutableStateOf(isCyimeSelected(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                enabled = isCyimeEnabled(context)
                selected = isCyimeSelected(context)
                delay(800)
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.Start,
        ) {
            Text(text = "欢迎使用 CyIME Lite", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(10.dp))
            Text(
                text = "轻量、纯离线的 26 键中英文输入法。按下面两步开启，马上就能开始打字。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(32.dp))

            Button(
                onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
                },
                enabled = !enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (enabled) "1. 已在系统中开启 ✓" else "1. 去系统设置中开启输入法")
            }

            Spacer(Modifier.height(12.dp))

            Button(
                onClick = {
                    val imm = context.getSystemService(InputMethodManager::class.java)
                    imm?.showInputMethodPicker()
                },
                enabled = enabled && !selected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (selected) "2. 已切换为当前输入法 ✓" else "2. 切换为当前输入法")
            }

            Spacer(Modifier.height(24.dp))

            OutlinedButton(
                onClick = {
                    SettingsPreferences.setSetupCompleted(context, true)
                    onCompleted()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (enabled && selected) "开始使用" else "先进入设置")
            }
        }
    }
}
