package com.kingzcheung.xime.service

import com.kingzcheung.xime.rime.RimeCandidate
import com.kingzcheung.xime.rime.RimeProcessResult

/** 变换结果：显示候选 + 平行的上屏动作映射。 */
internal data class CandidateTransformResult(
    val candidates: List<RimeCandidate>,
    val actions: List<CandidateAction>,
)

/** T9 场景候选快照（text + comment）。 */
data class PluginCandidateSnapshot(
    val text: String,
    val comment: String,
)

/** T9 候选注入项（极简离线版不再注入插件/通讯录/滑行候选，仅保留数据结构兼容调用签名）。 */
data class T9CandidateInjection(
    val anchorEngineIndex: Int?,
    val snapshot: PluginCandidateSnapshot,
    val contactName: Boolean? = null,
    val glideInput: String? = null,
)

/**
 * 候选词变换协调器（极简离线版空实现：无插件、无通讯录、无滑行备选）。
 */
internal class CandidateTransformCoordinator(private val service: XimeInputMethodService) {
    fun transformFor(result: RimeProcessResult): CandidateTransformResult? = null

    fun transform(
        inputText: String,
        preedit: String,
        engineCandidates: List<RimeCandidate>,
        asciiMode: Boolean,
        firstPage: Boolean = true,
    ): CandidateTransformResult? = null

    fun transformForT9(result: RimeProcessResult): List<T9CandidateInjection>? = null
}
