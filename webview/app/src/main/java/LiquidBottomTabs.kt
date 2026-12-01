package com.kyant.backdrop.catalog.components

import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.components.GlassMaterial.capsuleRefraction
import com.kyant.backdrop.catalog.components.GlassMaterial.capsuleSurface
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.catalog.utils.DampedDragAnimation
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.backdrop.drawBackdrop
import io.github.yawasau.speedbackup.webview.safeLens as lens
import com.kyant.shapes.Capsule
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

internal val LiquidBottomTabsHeight = 64.dp
private val tabPadding = 4.dp
private val indicatorHeight = LiquidBottomTabsHeight - tabPadding * 2

@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    selectableTabs: Int = tabsCount,
    pageDragPosition: () -> Float? = { null },
    predictiveBackPosition: () -> Float? = { null },
    isLightTheme: Boolean = !isSystemInDarkTheme(),
    accentColor: Color = if (isLightTheme) Color(0xFF0088FF) else Color(0xFF0091FF),
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    val glassControls=GlassMaterial.LocalControls.current
    val blurEnabled=GlassMaterial.LocalBlurEnabled.current
    val adaptive=rememberAdaptiveGlass(isLightTheme,"navigation")
    val sharedMaterial=remember(adaptive){NavigationGlassMaterial(adaptive)}
        val samplingActive=!com.kyant.backdrop.isRuntimeShaderSupported()&&GlassMaterial.LocalActive.current
    val containerColor = GlassMaterial.surface(isLightTheme).copy(alpha=glassControls.opacity)

    val tabsBackdrop = rememberLayerBackdrop()

    Box(
        modifier.width(IntrinsicSize.Min),
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        var barWidthPx by remember { mutableIntStateOf(0) }
        val tabWidth = with(density) {
            ((barWidthPx - 2 * tabPadding.toPx()) / tabsCount).coerceAtLeast(0f)
        }

        val panelOffset = 0f

        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        val externalIndex=selectedTabIndex()
        val latestExternal by rememberUpdatedState(externalIndex)
        val selectLatest by rememberUpdatedState(onTabSelected)
        val dampedDragAnimation = remember(animationScope,tabWidth,selectableTabs,isLtr) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTabIndex().toFloat(),
                valueRange = 0f..(selectableTabs - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 78f / 56f,
                onDragStarted = {},
                onDragStopped = {
                    val targetIndex = targetValue.fastRoundToInt().fastCoerceIn(0, selectableTabs - 1)
                    selectLatest(targetIndex)
                    animateToValue(targetIndex.toFloat())
                    animationScope.launch {
                        kotlinx.coroutines.delay(250)
                        if(latestExternal!=targetIndex)animateToValue(latestExternal.toFloat())

                    }
                },
                onDragCancelled = {
                    animateToValue(latestExternal.toFloat())
                },
                onDrag = { _, dragAmount ->
                    if (tabWidth > 0f) {
                        updateValue(
                            (targetValue + dragAmount.x / tabWidth * if (isLtr) 1f else -1f)
                                .fastCoerceIn(0f, (selectableTabs - 1).toFloat())
                        )
                    }
                }
            )
        }
        val capsuleActive by remember(dampedDragAnimation){derivedStateOf{dampedDragAnimation.pressProgress>0.001f}}
        val latestPageDrag by rememberUpdatedState(pageDragPosition)
        val latestPredictiveBack by rememberUpdatedState(predictiveBackPosition)
        // Read the pager directly in drawing: applying a second spring would lag the finger.
        val displayedPosition = remember(dampedDragAnimation) {
            { latestPredictiveBack()?.coerceIn(0f,(selectableTabs-1).toFloat()) ?: dampedDragAnimation.value }
        }
        LaunchedEffect(dampedDragAnimation) {
            var wasPredictive=false
            snapshotFlow { Triple(latestPredictiveBack(),latestPageDrag(),latestExternal) }.collectLatest { (predictive,drag,selected) ->
                if(predictive!=null) {
                    wasPredictive=true
                    dampedDragAnimation.snapToValue(predictive)
                } else if(wasPredictive) {
                    wasPredictive=false
                    dampedDragAnimation.snapToValue(selected.toFloat())
                } else if(drag!=null)dampedDragAnimation.updateValue(drag)
                else dampedDragAnimation.animateToValue(selected.toFloat())
            }
        }

        val interactiveHighlight = remember(animationScope, tabWidth, isLtr, displayedPosition) {
            InteractiveHighlight(
                animationScope = animationScope,
                position = { size, offset ->
                    Offset(
                        if (isLtr) (displayedPosition() + 0.5f) * tabWidth + panelOffset
                        else size.width - (displayedPosition() + 0.5f) * tabWidth + panelOffset,
                        size.height / 2f
                    )
                }
            )
        }

        Row(
            Modifier.onSizeChanged { barWidthPx = it.width }.then(if(capsuleActive)Modifier.preferredFrameRate(FrameRateCategory.High) else Modifier)
                .graphicsLayer {
                    translationX = panelOffset
                }
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { Capsule() },
                    highlight = { GlassMaterial.Rim },
                    shadow = null,
                    effects = {
                        with(sharedMaterial){applyMaterial(glassControls.adaptive,blurEnabled,glassControls.blurStrength)}
                        lens(GlassMaterial.LensDp.dp.toPx(), GlassMaterial.LensDp.dp.toPx()*glassControls.refraction/100f)
                    },
                    layerBlock = {
                        val progress = dampedDragAnimation.pressProgress
                        val scale = lerp(1f, 1f + 16f.dp.toPx() / size.width, progress)
                        scaleX = scale
                        scaleY = scale
                    },
                    onDrawBackdrop={draw->draw();if(glassControls.adaptive&&samplingActive){with(adaptive){capture(glassControls.sampleTick,draw)}}},
                    onDrawSurface = { drawRect(containerColor) }
                )
                .then(interactiveHighlight.modifier)
                .height(LiquidBottomTabsHeight)
                .fillMaxWidth()
                .padding(tabPadding),
            verticalAlignment = Alignment.CenterVertically,
            content = {content()}
        )

        CompositionLocalProvider(
            LocalLiquidBottomTabScale provides {
                lerp(1f, 1.2f, dampedDragAnimation.pressProgress)
            },
            LocalLiquidBottomTabSelectedLayer provides true
        ) {
            Row(
                Modifier
                    .clearAndSetSemantics {}
                    .alpha(0f)
                    .layerBackdrop(tabsBackdrop)
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { Capsule() },
                        effects = {
                            val progress = dampedDragAnimation.pressProgress
                            // The selection lens must sample the same material as the bar.
                            with(sharedMaterial){applyMaterial(glassControls.adaptive,blurEnabled,glassControls.blurStrength)}
                            lens(
                                24f.dp.toPx() * progress,
                                24f.dp.toPx() * progress * glassControls.refraction/100f
                            )
                        },
                        highlight = {
                            val progress = dampedDragAnimation.pressProgress
                            GlassMaterial.capsuleHighlight(progress)
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    .then(interactiveHighlight.modifier)
                    .height(indicatorHeight)
                    .fillMaxWidth()
                    .padding(horizontal = tabPadding)
                    .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
                verticalAlignment = Alignment.CenterVertically,
                content = {content()}
            )
        }

        if (tabWidth > 0f) Box(
            Modifier
                .padding(horizontal = tabPadding)
                .graphicsLayer {
                    translationX =
                        if (isLtr) displayedPosition() * tabWidth + panelOffset
                        else size.width - (displayedPosition() + 1f) * tabWidth + panelOffset
                }
                .then(interactiveHighlight.gestureModifier)
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                    shape = { Capsule() },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        capsuleRefraction(progress,strength=glassControls.refraction/100f)
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        GlassMaterial.capsuleHighlight(progress)
                    },
                    shadow = {
                        val progress = dampedDragAnimation.pressProgress
                        GlassMaterial.capsuleShadow(progress)
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        GlassMaterial.capsuleInnerShadow(progress)
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        capsuleSurface(isLightTheme,progress)
                    }
                )
                .height(indicatorHeight)
                .fillMaxWidth(1f / tabsCount)
        )
    }
}
