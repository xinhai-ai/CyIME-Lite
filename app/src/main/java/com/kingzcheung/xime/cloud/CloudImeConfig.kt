package com.kingzcheung.xime.cloud

import android.content.Context

/**
 * 私有云端异步推理模型选择（默认 OFF，关闭时零网络请求）。
 * 支持「含章·通变」、「知意」和「双模型联合」，按需随时切换。
 */
enum class CloudModelMode(val id: String, val label: String, val description: String) {
    OFF("off", "关闭（纯离线）", "不发任何网络请求，仅使用本地 Rime 词库"),
    TONGBIAN("tongbian", "含章·通变", "按拼音直接生成整句，擅长长句、重度拼写纠错与中英混输"),
    ZHIYI("zhiyi", "知意", "结合光标前文为候选打分重排，擅长语境同音消歧"),
    BOTH("both", "双模型联合", "先用含章·通变生成长句/混输候选，再由知意结合前文统一重排");

    companion object {
        fun of(id: String?): CloudModelMode = entries.firstOrNull { it.id == id } ?: OFF
    }
}

enum class CloudProvider(val id: String, val label: String) {
    WEBSOCKET("websocket", "WebSocket 长连接（自建 / Cloudflare Tunnel）"),
    HUAWEI_FG("huawei_fg", "华为云 FunctionGraph（免备案 AK/SK 直调）"),
    GENERIC_HTTP("generic_http", "通用 HTTP 接口（阿里云 FC / 自建服务器）");

    companion object {
        fun of(id: String?): CloudProvider = entries.firstOrNull { it.id == id } ?: WEBSOCKET
    }
}

data class CloudImeSettings(
    val mode: CloudModelMode = CloudModelMode.OFF,
    val provider: CloudProvider = CloudProvider.WEBSOCKET,
    val huaweiRegion: String = "cn-north-4",
    val huaweiProjectId: String = "",
    val huaweiFunctionUrn: String = "",
    val huaweiAk: String = "",
    val huaweiSk: String = "",
    val httpUrl: String = "",
    val httpToken: String = "",
    val sendContext: Boolean = true,
    val debounceMs: Int = 180,
) {
    val isEnabled: Boolean get() = mode != CloudModelMode.OFF

    val isConfigured: Boolean
        get() = when (provider) {
            CloudProvider.WEBSOCKET ->
                httpUrl.startsWith("wss://", ignoreCase = true) ||
                    httpUrl.startsWith("ws://", ignoreCase = true) ||
                    httpUrl.startsWith("https://", ignoreCase = true) ||
                    httpUrl.startsWith("http://", ignoreCase = true)
            CloudProvider.HUAWEI_FG ->
                huaweiRegion.isNotBlank() &&
                    huaweiProjectId.isNotBlank() &&
                    huaweiFunctionUrn.isNotBlank() &&
                    huaweiAk.isNotBlank() &&
                    huaweiSk.isNotBlank()
            CloudProvider.GENERIC_HTTP ->
                httpUrl.startsWith("https://", ignoreCase = true) ||
                    httpUrl.startsWith("http://", ignoreCase = true)
        }

    val isActive: Boolean get() = isEnabled && isConfigured
}

/**
 * 单独存放在 `cyime_cloud_settings` 中，避免敏感 AK/SK/Token 被明文打包进通用备份文件。
 */
object CloudImeConfig {
    private const val PREFS_NAME = "cyime_cloud_settings"
    private const val KEY_MODE = "mode"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_HW_REGION = "hw_region"
    private const val KEY_HW_PROJECT = "hw_project_id"
    private const val KEY_HW_URN = "hw_function_urn"
    private const val KEY_HW_AK = "hw_ak"
    private const val KEY_HW_SK = "hw_sk"
    private const val KEY_HTTP_URL = "http_url"
    private const val KEY_HTTP_TOKEN = "http_token"
    private const val KEY_SEND_CONTEXT = "send_context"
    private const val KEY_DEBOUNCE_MS = "debounce_ms"

    @Volatile
    private var cached: CloudImeSettings? = null

    fun load(context: Context): CloudImeSettings {
        CloudNetworkStats.ensureLoaded(context)
        cached?.let { return it }
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CloudImeSettings(
            mode = CloudModelMode.of(p.getString(KEY_MODE, null)),
            provider = CloudProvider.of(p.getString(KEY_PROVIDER, null)),
            huaweiRegion = p.getString(KEY_HW_REGION, "cn-north-4").orEmpty().trim().ifEmpty { "cn-north-4" },
            huaweiProjectId = p.getString(KEY_HW_PROJECT, "").orEmpty().trim(),
            huaweiFunctionUrn = p.getString(KEY_HW_URN, "").orEmpty().trim(),
            huaweiAk = p.getString(KEY_HW_AK, "").orEmpty().trim(),
            huaweiSk = p.getString(KEY_HW_SK, "").orEmpty().trim(),
            httpUrl = p.getString(KEY_HTTP_URL, "").orEmpty().trim(),
            httpToken = p.getString(KEY_HTTP_TOKEN, "").orEmpty().trim(),
            sendContext = p.getBoolean(KEY_SEND_CONTEXT, true),
            debounceMs = p.getInt(KEY_DEBOUNCE_MS, 180).coerceIn(80, 600),
        ).also { cached = it }
    }

    fun save(context: Context, settings: CloudImeSettings) {
        val normalized = settings.copy(
            huaweiRegion = settings.huaweiRegion.trim().ifEmpty { "cn-north-4" },
            huaweiProjectId = settings.huaweiProjectId.trim(),
            huaweiFunctionUrn = settings.huaweiFunctionUrn.trim(),
            huaweiAk = settings.huaweiAk.trim(),
            huaweiSk = settings.huaweiSk.trim(),
            httpUrl = settings.httpUrl.trim(),
            httpToken = settings.httpToken.trim(),
            debounceMs = settings.debounceMs.coerceIn(80, 600),
        )
        cached = normalized
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, normalized.mode.id)
            .putString(KEY_PROVIDER, normalized.provider.id)
            .putString(KEY_HW_REGION, normalized.huaweiRegion)
            .putString(KEY_HW_PROJECT, normalized.huaweiProjectId)
            .putString(KEY_HW_URN, normalized.huaweiFunctionUrn)
            .putString(KEY_HW_AK, normalized.huaweiAk)
            .putString(KEY_HW_SK, normalized.huaweiSk)
            .putString(KEY_HTTP_URL, normalized.httpUrl)
            .putString(KEY_HTTP_TOKEN, normalized.httpToken)
            .putBoolean(KEY_SEND_CONTEXT, normalized.sendContext)
            .putInt(KEY_DEBOUNCE_MS, normalized.debounceMs)
            .apply()
    }
}
