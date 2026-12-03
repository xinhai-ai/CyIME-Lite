package com.kingzcheung.xime

import android.app.Application
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.keyboard.AppFonts
import com.kingzcheung.xime.ui.theme.KeyboardThemes
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class XimeApplication : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        // 极简内存占用：仅保留 2 MB 内存缓存与 8 MB 磁盘缓存
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizeBytes(2 * 1024 * 1024)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_cache"))
                    .maxSizeBytes(8L * 1024 * 1024)
                    .build()
            }
            .build()
    }

    companion object {
        private const val TAG = "XimeApplication"
    }

    private val applicationScope = CoroutineScope(Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        FileLogger.fileHeader = com.kingzcheung.xime.platform.AndroidPlatform.diagnosticHeader(
            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        )
        FileLogger.init(this)

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                FileLogger.e("CrashHandler", "Uncaught exception on thread: ${thread.name}", throwable)
                FileLogger.flushNow()
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }

        SettingsPreferences.initializeIncognitoForVersion(this, BuildConfig.VERSION_CODE)

        // 键盘和设置页都收起后及时回收 Java 堆内存
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) =
                com.kingzcheung.xime.service.HeapReclaim.onActivityStarted()
            override fun onActivityStopped(activity: android.app.Activity) =
                com.kingzcheung.xime.service.HeapReclaim.onActivityStopped()
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })

        com.kingzcheung.xime.settings.StorageHousekeeping.sweepAtStartup(this, applicationScope)
        com.kingzcheung.xime.settings.LanguagePreferences.initialize(this)
        com.kingzcheung.xime.ui.theme.VisualStyles.current = SettingsPreferences.getVisualStyle(this)
        com.kingzcheung.xime.ui.theme.KeyShapes.current = SettingsPreferences.getKeyShape(this)
        AppFonts.initialize(this)

        KeyboardThemes.initFromConfig(this)
        SettingsPreferences.defaultKeyboardTheme = KeysConfigHelper.loadDefaultThemeId(this)
        SettingsPreferences.defaultDarkMode = KeysConfigHelper.loadDefaultDarkMode(this)
        SettingsPreferences.applyForkThemeDefaults(this)

        preInitializeRimeEngine()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            com.kingzcheung.xime.service.HeapReclaim.onTrimMemory()
        }
    }

    private fun preInitializeRimeEngine() {
        if (RimeEngine.isInitialized()) return
        applicationScope.launch {
            try {
                RimeConfigHelper.prepareAutomatically(this@XimeApplication)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pre-initialize Rime engine", e)
            }
        }
    }
}
