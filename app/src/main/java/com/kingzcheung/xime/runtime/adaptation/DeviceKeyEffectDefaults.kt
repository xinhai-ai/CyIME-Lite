package com.kingzcheung.xime.runtime.adaptation

data class KeyEffectDefaults(val animation: Boolean, val glow: Boolean)

/** First-run key effects follow the shared [PerformanceTiers]: motion from medium, glow only on high. */
object DeviceKeyEffectDefaults {
    fun choose(device: DeviceCapabilities,
               thresholds: PerformanceTiers.CpuThresholds? = PerformanceTiers.cpuThresholds): KeyEffectDefaults {
        // 精简省电版默认关闭按键动画与炫光，降低渲染功耗与内存占用。
        return KeyEffectDefaults(animation = false, glow = false)
    }
}
