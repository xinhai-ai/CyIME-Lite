package com.kingzcheung.xime

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.settings.SettingsNavigationRequest
import com.kingzcheung.xime.ui.settings.SettingsScreen
import com.kingzcheung.xime.ui.settings.SetupWizardScreen
import com.kingzcheung.xime.ui.theme.XimeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var settingsNavigationRequest by mutableStateOf<SettingsNavigationRequest?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("open_fragment")?.let { route ->
            settingsNavigationRequest = SettingsNavigationRequest(
                route, (settingsNavigationRequest?.id ?: 0) + 1,
            )
        }
    }

    companion object {
        private const val TAG = "MainActivity"
    }

    private val exitSettingsTask = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = finishAndRemoveTask()
    }

    override fun onDestroy() {
        prewarmScope.cancel()
        super.onDestroy()
    }

    private val prewarmScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private fun prewarmKeyboardConfig() {
        if (RimeEngine.isInitialized()) return
        prewarmScope.launch {
            try {
                KeysConfigHelper.loadConfig(this@MainActivity)
            } catch (e: Exception) {
                Log.w(TAG, "Keyboard config pre-warm failed, will load on demand", e)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(exitSettingsTask)
        enableEdgeToEdge()
        prewarmKeyboardConfig()

        val openFragment = intent?.getStringExtra("open_fragment")

        setContent {
            com.kingzcheung.xime.ui.i18n.ProvideUiTranslations {
                val context = this
                val setupCompleted = SettingsPreferences.isSetupCompleted(context)
                var showWizard by remember { mutableStateOf(!setupCompleted) }
                var darkMode by remember { mutableIntStateOf(SettingsPreferences.getEffectiveDarkMode(context)) }
                var keyboardTheme by remember { mutableStateOf(SettingsPreferences.getKeyboardTheme(context)) }

                DisposableEffect(context) {
                    val preferences = SettingsPreferences.getPrefsPublic(context)
                    val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                        if (key == null || key == "keyboard_theme" || key == "dark_mode") {
                            darkMode = SettingsPreferences.getEffectiveDarkMode(context)
                            keyboardTheme = SettingsPreferences.getKeyboardTheme(context)
                        }
                    }
                    preferences.registerOnSharedPreferenceChangeListener(listener)
                    onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
                }

                val isDarkTheme = when (darkMode) {
                    2 -> isSystemInDarkTheme()
                    1 -> true
                    else -> false
                }

                XimeTheme(darkTheme = isDarkTheme, themeId = keyboardTheme) {
                    val view = LocalView.current
                    if (!view.isInEditMode) {
                        DisposableEffect(isDarkTheme) {
                            val window = (view.context as? ComponentActivity)?.window
                            if (window != null) {
                                val controller = WindowInsetsControllerCompat(window, view)
                                controller.isAppearanceLightStatusBars = !isDarkTheme
                                controller.isAppearanceLightNavigationBars = !isDarkTheme
                            }
                            onDispose { }
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        com.kingzcheung.xime.ui.settings.SettingsWidthLimit {
                            if (showWizard) {
                                SetupWizardScreen(
                                    visible = true,
                                    onNavigateToSchemaSettings = { showWizard = false },
                                    onCompleted = { showWizard = false }
                                )
                            } else {
                                SettingsScreen(
                                    initialRoute = openFragment,
                                    navigationRequest = settingsNavigationRequest,
                                    onThemeChanged = {
                                        darkMode = SettingsPreferences.getEffectiveDarkMode(context)
                                        keyboardTheme = SettingsPreferences.getKeyboardTheme(context)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
