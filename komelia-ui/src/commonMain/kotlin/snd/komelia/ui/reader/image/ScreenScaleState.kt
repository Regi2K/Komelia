package snd.komelia.ui.reader.image

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.Orientation.Horizontal
import androidx.compose.foundation.gestures.Orientation.Vertical
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

private val logger = KotlinLogging.logger {}

class ScreenScaleState {
    val zoom = MutableStateFlow(1f)
    private val zoomLimits = MutableStateFlow(1.0f..5f)
    private var currentOffset = Offset.Zero

    val areaSize = MutableStateFlow(IntSize.Zero)
    val targetSize = MutableStateFlow(Size(1f, 1f))

    val offsetXLimits = MutableStateFlow(-1f..1f)
    val offsetYLimits = MutableStateFlow(-1f..1f)

    private val scrollScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val velocityTracker = VelocityTracker()

    val scrollOrientation = MutableStateFlow<Orientation?>(null)
    val scrollReversed = MutableStateFlow(false)
    private val scrollState = MutableStateFlow<ScrollableState?>(null)

    val transformation = MutableStateFlow(Transformation(offset = Offset.Zero, scale = 1f))

    @Volatile
    var composeScope: CoroutineScope? = null

    @Volatile
    private var scrollJob: Job? = null

    @Volatile
    private var enableOverscrollArea = false

    @Volatile
    private var zoomJob: Job? = null

    /**
     * Whether user gestures may zoom out below "fit to screen". Only the continuous reader enables it,
     * because it is the only one that can lay out more content in the extra space.
     */
    @Volatile
    var allowZoomOutBeyondFit = false

    /**
     * Set by user zoom gestures (pinch, double tap + drag). While set, the zoom may go below
     * the "fit to screen" limit (the page becomes smaller than the screen) and stays there,
     * so the content can still be scrolled. It is cleared when the zoom is set programmatically
     * ([setZoom], [apply], [setTargetSize] with zoom) or when a gesture ends at or above the limit.
     */
    @Volatile
    private var overZoomOutAllowed = false

    fun scaleFor100PercentZoom() =
        max(
            areaSize.value.width.toFloat() / targetSize.value.width,
            areaSize.value.height.toFloat() / targetSize.value.height
        )

    fun scaleForFullVisibility() =
        min(
            areaSize.value.width.toFloat() / targetSize.value.width,
            areaSize.value.height.toFloat() / targetSize.value.height
        )

    fun zoomToScale(zoom: Float) = zoom * scaleFor100PercentZoom()

    private fun limitTargetInsideArea(areaSize: IntSize, targetSize: Size, zoom: Float?) {
        this.areaSize.value = areaSize
        this.targetSize.value = Size(
            width = targetSize.width,
            height = targetSize.height
        )
        zoomLimits.value = (scaleForFullVisibility() / scaleFor100PercentZoom())..zoomLimits.value.endInclusive
        if (zoom != null) {
            overZoomOutAllowed = false
            this.zoom.value = zoom
        }

        applyLimits()
    }

    fun setAreaSize(areaSize: IntSize) {
        this.areaSize.value = areaSize
        if (targetSize.value == Size(1f, 1f)) {
            setTargetSize(areaSize.toSize())
        }
    }

    fun setTargetSize(targetSize: Size, zoom: Float? = null) {
        if (targetSize == this.targetSize.value && zoom == this.zoom.value) return
        limitTargetInsideArea(areaSize.value, targetSize, zoom)
    }

    private fun minZoom(): Float {
        val min = zoomLimits.value.start
        return if (overZoomOutAllowed) min * OVER_ZOOM_OUT_FACTOR else min
    }

    private fun coerceZoom(zoom: Float) = zoom.coerceIn(minZoom(), zoomLimits.value.endInclusive)

    private fun applyLimits() {
        zoom.value = coerceZoom(zoom.value)
        val scale = zoomToScale(zoom.value)
        offsetXLimits.update { offsetLimits(targetSize.value.width * scale, areaSize.value.width.toFloat()) }
        offsetYLimits.update { offsetLimits(targetSize.value.height * scale, areaSize.value.height.toFloat()) }

        currentOffset = Offset(
            currentOffset.x.coerceIn(offsetXLimits.value),
            currentOffset.y.coerceIn(offsetYLimits.value),
        )

        val newTransform = Transformation(offset = currentOffset, scale = zoomToScale(zoom.value))
        transformation.value = newTransform
    }

    private fun offsetLimits(targetSize: Float, areaSize: Float): ClosedFloatingPointRange<Float> {
        val areaCenter = areaSize / 2
        val targetCenter = targetSize / 2
        val extra = (targetCenter - areaCenter).coerceAtLeast(0f)
        val overscroll = if (enableOverscrollArea) areaCenter else 0f
        return -extra - overscroll..extra + overscroll
    }

    fun scrollTo(offset: Offset) {
        val coroutineScope = composeScope
        check(coroutineScope != null)
        scrollJob?.cancel()
        scrollJob = coroutineScope.launch {
            logger.info { "current offset $currentOffset" }
            AnimationState(
                typeConverter = Offset.VectorConverter,
                initialValue = currentOffset,
            ).animateTo(
                targetValue = offset,
                animationSpec = tween(durationMillis = 1000)
            ) {
                currentOffset = value
                applyLimits()
            }
            logger.info { "scrolled to offset $currentOffset" }
        }
    }

    suspend fun performFling(spec: DecayAnimationSpec<Offset>) {
        if (isZoomAnimating) {
            velocityTracker.resetTracking()
            return
        }
        val scale = transformation.value.scale
        val velocity = velocityTracker.calculateVelocity().div(scale)
        velocityTracker.resetTracking()

        var lastValue = Offset(0f, 0f)
        AnimationState(
            typeConverter = Offset.VectorConverter,
            initialValue = Offset.Zero,
            initialVelocity = Offset(velocity.x, velocity.y),
        ).animateDecay(spec) {
            val delta = value - lastValue
            lastValue = value

            if (scrollState.value == null) {
                val canPanHorizontally = when {
                    delta.x < 0 -> canPanLeft()
                    delta.x > 0 -> canPanRight()
                    else -> false
                }
                val canPanVertically = when {
                    delta.y > 0 -> canPanDown()
                    delta.y < 0 -> canPanUp()
                    else -> false
                }
                if (!canPanHorizontally && !canPanVertically) {
                    this.cancelAnimation()
                    return@animateDecay
                }
            }

            addPan(delta)
        }
    }

    private fun canPanUp(): Boolean {
        return currentOffset.y > offsetYLimits.value.start
    }

    private fun canPanDown(): Boolean {
        return currentOffset.y < offsetYLimits.value.endInclusive
    }

    private fun canPanLeft(): Boolean {
        return currentOffset.x > offsetXLimits.value.start
    }

    private fun canPanRight(): Boolean {
        return currentOffset.x < offsetXLimits.value.endInclusive
    }

    fun addPan(pan: Offset) {
        val zoomToScale = zoomToScale(zoom.value)
        val newOffset = currentOffset + (pan * zoomToScale)
        currentOffset = newOffset
        applyLimits()
        val delta = (newOffset - currentOffset)

        when (scrollOrientation.value) {
            Vertical -> applyScroll((delta / -zoomToScale).y)
            Horizontal -> applyScroll((delta / -zoomToScale).x)
            null -> {}
        }
    }

    fun addPan(changes: List<PointerInputChange>, pan: Offset) {
        changes.forEach { velocityTracker.addPointerInputChange(it) }
        addPan(pan)
    }

    private fun applyScroll(value: Float) {
        if (value == 0f) return
        val scrollState = this.scrollState.value
        if (scrollState != null) {
            scrollScope.launch { scrollState.scrollBy(if (scrollReversed.value) -value else value) }
        }
    }

    fun multiplyZoom(zoomMultiplier: Float, focus: Offset = Offset.Zero) {
        setZoom(zoom.value * zoomMultiplier, focus)
    }

    fun addZoom(addZoom: Float, focus: Offset = Offset.Zero) {
        setZoom(zoom.value + addZoom, focus)
    }

    fun setScrollState(scrollableState: ScrollableState?) {
        this.scrollState.value = scrollableState
    }

    fun setScrollOrientation(orientation: Orientation, reversed: Boolean) {
        this.scrollOrientation.value = orientation
        this.scrollReversed.value = reversed
    }

    fun setZoom(zoom: Float, focus: Offset = Offset.Zero) {
        overZoomOutAllowed = false
        setZoomInternal(zoom, focus)
    }

    private fun setZoomInternal(zoom: Float, focus: Offset) {
        val newZoom = coerceZoom(zoom)
        val newOffset = Transformation.offsetOf(
            point = transformation.value.pointOf(focus),
            transformedPoint = focus,
            scale = zoomToScale(newZoom)
        )
        this.currentOffset = newOffset
        this.zoom.value = newZoom
        applyLimits()
    }

    /**
     * Same as [setZoom] but keeps a fixed content [point] under [focus]. Used by animations so that
     * offset clamping on previous frames does not make the focal point drift.
     */
    private fun setZoomAround(point: Offset, focus: Offset, zoom: Float) {
        val newZoom = coerceZoom(zoom)
        this.currentOffset = Transformation.offsetOf(
            point = point,
            transformedPoint = focus,
            scale = zoomToScale(newZoom)
        )
        this.zoom.value = newZoom
        applyLimits()
    }

    /** True while a double tap zoom animation is running. User zoom/pan input is ignored during it. */
    val isZoomAnimating: Boolean
        get() = zoomJob?.isActive == true

    /**
     * Zoom change coming from a user gesture (pinch or double tap + drag).
     * Unlike [multiplyZoom] it may go below the "fit to screen" zoom (if [allowZoomOutBeyondFit]) and stays there.
     * Ignored while a zoom animation is running.
     */
    fun zoomGesture(zoomMultiplier: Float, focus: Offset = Offset.Zero) {
        if (isZoomAnimating) return
        if (allowZoomOutBeyondFit) overZoomOutAllowed = true
        setZoomInternal(zoom.value * zoomMultiplier, focus)
    }

    /** Double tap + drag: dragging down zooms in, dragging up zooms out. */
    fun zoomGestureByDrag(dragDeltaY: Float, focus: Offset) {
        val height = areaSize.value.height.coerceAtLeast(1)
        zoomGesture(exp(DRAG_ZOOM_RANGE * dragDeltaY / height), focus)
    }

    /** Call when a zoom gesture ends: drops the zoom-out allowance if the zoom is back at/above fit-to-screen. */
    fun endZoomGesture() {
        if (zoom.value >= zoomLimits.value.start) {
            overZoomOutAllowed = false
            applyLimits()
        }
    }

    private fun cancelZoomAnimation() {
        zoomJob?.cancel()
        zoomJob = null
    }

    /** Animates the zoom to [targetZoom] keeping the content under [focus] (relative to the area center) in place. */
    fun animateZoomTo(
        targetZoom: Float,
        focus: Offset = Offset.Zero,
        durationMillis: Int = ZOOM_ANIMATION_MS,
    ) {
        if (isZoomAnimating) return
        val startZoom = zoom.value
        val target = coerceZoom(targetZoom)
        val coroutineScope = composeScope
        if (coroutineScope == null || abs(target - startZoom) < 0.0001f) {
            setZoomInternal(target, focus)
            if (target >= zoomLimits.value.start) overZoomOutAllowed = false
            applyLimits()
            return
        }

        val focalPoint = transformation.value.pointOf(focus)
        zoomJob = coroutineScope.launch {
            AnimationState(initialValue = 0f).animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis, easing = FastOutSlowInEasing)
            ) {
                // interpolate in log space so the zoom speed feels constant
                setZoomAround(focalPoint, focus, startZoom * (target / startZoom).pow(value))
            }
            if (target >= zoomLimits.value.start) overZoomOutAllowed = false
            applyLimits()
        }
    }

    /**
     * Double tap behaviour:
     * - zoomed out below fit-to-screen: returns to fit-to-screen
     * - zoomed in: zooms back out to fit-to-screen
     * - page (nearly) fully visible: zooms in around [focus]
     */
    fun toggleZoomAt(focus: Offset) {
        if (isZoomAnimating) return
        val fit = zoomLimits.value.start
        when {
            zoom.value < fit * 0.98f || zoom.value > fit * 1.1f -> animateZoomTo(fit, focus)
            else -> animateZoomTo(max(1f, fit * DOUBLE_TAP_ZOOM_IN_FACTOR), focus)
        }
    }

    fun setOffset(offset: Offset) {
        currentOffset = offset
        applyLimits()
    }

    fun enableOverscrollArea(enable: Boolean) {
        this.enableOverscrollArea = enable
        applyLimits()
    }

    fun apply(other: ScreenScaleState) {
        scrollJob?.cancel()
        cancelZoomAnimation()
        overZoomOutAllowed = false
        currentOffset = other.currentOffset

        if (other.targetSize.value != this.targetSize.value || other.zoom.value != this.zoom.value) {
            this.areaSize.value = other.areaSize.value
            this.targetSize.value = Size(
                width = other.targetSize.value.width,
                height = other.targetSize.value.height
            )
            zoomLimits.value = (scaleForFullVisibility() / scaleFor100PercentZoom())..zoomLimits.value.endInclusive
            this.zoom.value = other.zoom.value
        }
        applyLimits()
    }

    private companion object {
        /** How far (relative to the fit-to-screen zoom) a gesture can zoom out before springing back */
        const val OVER_ZOOM_OUT_FACTOR = 0.5f

        /** Zoom multiplier for dragging the whole screen height during double tap + drag (e^4) */
        const val DRAG_ZOOM_RANGE = 4f

        /** Double tap zoom-in target is this many times the fit-to-screen zoom (at least 100%) */
        const val DOUBLE_TAP_ZOOM_IN_FACTOR = 2.5f

        const val ZOOM_ANIMATION_MS = 300
    }

    data class Transformation(
        val offset: Offset,
        val scale: Float,
    ) {
        fun pointOf(transformedPoint: Offset) = (transformedPoint - offset) / scale

        companion object {
            // is derived from the equation `point = (transformedPoint - offset) / scale`
            fun offsetOf(point: Offset, transformedPoint: Offset, scale: Float) =
                transformedPoint - point * scale
        }
    }
}
