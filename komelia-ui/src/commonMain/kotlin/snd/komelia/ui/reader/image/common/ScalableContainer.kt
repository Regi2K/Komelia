package snd.komelia.ui.reader.image.common

import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.Orientation.Horizontal
import androidx.compose.foundation.gestures.Orientation.Vertical
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import snd.komelia.ui.LocalKeyEvents
import snd.komelia.ui.LocalPlatform
import snd.komelia.ui.platform.PlatformType.WEB_KOMF
import snd.komelia.ui.reader.image.ScreenScaleState
import kotlin.math.abs

@Composable
fun ScalableContainer(
    scaleState: ScreenScaleState,
    /**
     * Lay the content out in a viewport that grows by 1/scale along the scroll axis when zoomed out below
     * fit-to-screen, so the scaled-down content still fills the screen (more pages are visible instead of empty bars).
     */
    expandViewportWhenZoomedOut: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val platform = LocalPlatform.current
    var isCtrlPressed by remember { mutableStateOf(false) }
    val keyEvents: SharedFlow<KeyEvent> = LocalKeyEvents.current
    LaunchedEffect(Unit) {
        keyEvents.collect { event ->
            isCtrlPressed =
                if (platform == WEB_KOMF) event.isShiftPressed
                else event.isCtrlPressed
        }
    }

    val areaSize = scaleState.areaSize.collectAsState().value
    val currentTransforms = scaleState.transformation.collectAsState().value
    val areaCenter = remember(areaSize) { Offset(areaSize.width / 2f, areaSize.height / 2f) }

    val flingScope = rememberCoroutineScope()
    val flingSpec = rememberSplineBasedDecay<Offset>()
    var flingInProgress by remember { mutableStateOf(false) }
    val scrollOrientation = scaleState.scrollOrientation.collectAsState().value ?: Vertical
    val scrollConfig = remember { platformScrollConfig() }
    val density = LocalDensity.current

    val areaKnown = areaSize.width > 0 && areaSize.height > 0
    val expansion =
        if (expandViewportWhenZoomedOut && areaKnown && currentTransforms.scale > 0f)
            (scaleState.scaleForFullVisibility() / currentTransforms.scale).coerceAtLeast(1f)
        else 1f
    // the scaled container covers the whole screen, so gestures work on every part of it
    val containerSizeModifier =
        if (expandViewportWhenZoomedOut && areaKnown) with(density) {
            Modifier.requiredSize(
                width = (areaSize.width * expansion).toDp(),
                height = (areaSize.height * expansion).toDp()
            )
        } else Modifier

    Box(
        contentAlignment = Alignment.Center,
        modifier = containerSizeModifier
            .graphicsLayer {
                scaleX = currentTransforms.scale
                scaleY = currentTransforms.scale
                translationX = currentTransforms.offset.x
                translationY = currentTransforms.offset.y
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = {
                        flingScope.launch {
                            flingInProgress = true
                            scaleState.performFling(flingSpec)
                            flingInProgress = false
                        }
                    },
                    onDrag = { _, _ -> }
                )

            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (flingInProgress) {
                        flingScope.coroutineContext.cancelChildren()
                        flingInProgress = false
                        down.consume()
                    }
                }

            }
            .pointerInput(areaSize) {
                detectTransformGestures(onGestureEnd = scaleState::endZoomGesture) { event, centroid, pan, zoom, _ ->
                    // input is ignored while the double tap zoom animation is running
                    if (scaleState.isZoomAnimating) return@detectTransformGestures
                    if (zoom != 1.0f) {
                        // can go below fit-to-screen zoom while pinching and stays there
                        scaleState.zoomGesture(zoom, centroid - Offset(size.width / 2f, size.height / 2f))
                    } else {
                        scaleState.addPan(event, pan)
                    }
                }
            }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                val scrollDelta = with(density) { with(scrollConfig) { calculateMouseWheelScroll(event, size) } }
                if (isCtrlPressed) {
                    val centroid = event.changes[0].position
                    val delta = if (scrollDelta.y != 0f) scrollDelta.y else scrollDelta.x
                    val zoom = if (delta >= 0) 0.2f else -0.2f
                    scaleState.addZoom(zoom, centroid - areaCenter)
                } else {
                    val maxDelta = if (abs(scrollDelta.y) > abs(scrollDelta.x)) scrollDelta.y else scrollDelta.x
                    val pan = (if (scaleState.scrollReversed.value) -maxDelta else maxDelta)
                    when (scrollOrientation) {
                        Vertical -> scaleState.addPan(Offset(0f, pan))
                        Horizontal -> scaleState.addPan(Offset(pan, 0f))
                    }

                }
            }
    ) {
        if (expandViewportWhenZoomedOut) {
            // pages keep their size across the cross axis, only the scroll axis viewport grows
            val contentSizeModifier = if (!areaKnown) Modifier else with(density) {
                when (scrollOrientation) {
                    Vertical -> Modifier.requiredSize(
                        width = areaSize.width.toDp(),
                        height = (areaSize.height * expansion).toDp()
                    )

                    Horizontal -> Modifier.requiredSize(
                        width = (areaSize.width * expansion).toDp(),
                        height = areaSize.height.toDp()
                    )
                }
            }
            Box(modifier = contentSizeModifier, content = content)
        } else {
            content()
        }
    }
}

private fun Modifier.onPointerEvent(
    eventType: PointerEventType,
    pass: PointerEventPass = PointerEventPass.Main,
    onEvent: AwaitPointerEventScope.(event: PointerEvent) -> Unit
): Modifier = composed {
    val currentEventType by rememberUpdatedState(eventType)
    val currentOnEvent by rememberUpdatedState(onEvent)
    pointerInput(pass) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(pass)
                if (event.type == currentEventType) {
                    currentOnEvent(event)
                }
            }
        }
    }
}
