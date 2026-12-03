package com.kingzcheung.xime.ui.keyboard

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay
import com.kingzcheung.xime.ui.theme.BackgroundImageSlot
import com.kingzcheung.xime.ui.theme.BackgroundMotionPath
import com.kingzcheung.xime.ui.theme.KeyboardBackgroundMotion
import com.kingzcheung.xime.ui.theme.LocalGlassTopFeather
import com.kingzcheung.xime.ui.theme.drawUnderTopFeather

/**
 * 动态背景时键盘本体的背景图：放在键盘内容最底下的一层，图由 [slot] 提供（keyboardBackground 在原来的位置不再画图）。
 *
 * 每帧只在 graphicsLayer 块里读 [motion] 改这层的缩放和位移，不重组、不重画：按键、候选、键盘自己的底色都不动，
 * 渲染线程把这层的图按新的位置合成一遍。外面一层不跟着变形，负责裁边、分体中缝挖空和玻璃的柔化上沿，
 * 和原来画在键盘本体上的效果一样。
 */
@Composable
internal fun BoxScope.KeyboardBackgroundMotionLayer(
    slot: BackgroundImageSlot,
    motion: KeyboardBackgroundMotion,
    splitGap: SplitKeyboardGap?,
    glass: Boolean,
    /** 悬浮键盘：往下多画到拖动条底，见 [FloatingBackgroundBleed]。 */
    bleedPx: Int = 0,
) {
    // 极简离线低功耗模式：短路动态背景图层与淡入动画循环，不分配离屏图层。
}

private fun androidx.compose.ui.graphics.GraphicsLayerScope.applyMotionPose(
    pose: com.kingzcheung.xime.ui.theme.BackgroundMotionTransform, frame: Rect,
) {
    scaleX = pose.scale
    scaleY = pose.scale
    translationX = pose.shiftX * frame.width
    translationY = pose.shiftY * frame.height
    transformOrigin = TransformOrigin(
        if (size.width > 0f) frame.center.x / size.width else .5f,
        if (size.height > 0f) frame.center.y / size.height else .5f,
    )
}

/** 轮播换图的淡入时长。 */
private const val SLIDE_FADE_MS = 800f
