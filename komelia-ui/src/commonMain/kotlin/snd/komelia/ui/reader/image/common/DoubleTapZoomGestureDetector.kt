package snd.komelia.ui.reader.image.common

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.unit.dp

/**
 * Detects single taps, double taps and "double tap + drag" gestures.
 *
 * - **tap**: [onTap] is called once it is certain that no second tap follows
 *   (i.e. after the system double tap timeout).
 * - **double tap**: [onDoubleTap] is called when the second tap is released without moving.
 * - **double tap + drag**: the second touch is held and moved. [onZoomDragStart] is called once the touch
 *   slop is passed, then [onZoomDrag] with the vertical movement delta, and [onZoomDragEnd] when
 *   the finger is lifted. All pointer changes of this gesture are consumed, so children (pan/fling handlers)
 *   don't react to it.
 *
 * Events are observed in the [PointerEventPass.Initial] pass and are never consumed before the touch slop
 * of the second tap is exceeded, so panning and pinching of child nodes keeps working.
 * Any multi-touch or movement of the first touch cancels the detection.
 */
suspend fun PointerInputScope.detectTapAndDoubleTapZoom(
    onTap: (Offset) -> Unit,
    onDoubleTap: (Offset) -> Unit,
    onZoomDragStart: (Offset) -> Unit,
    onZoomDrag: (deltaY: Float) -> Unit,
    onZoomDragEnd: () -> Unit,
) {
    val doubleTapSlop = 100.dp.toPx()
    awaitEachGesture {
        val touchSlop = viewConfiguration.touchSlop
        var down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)

        while (true) {
            val up = awaitTapUp(down, touchSlop) ?: return@awaitEachGesture

            val secondDown = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
                awaitNextDown()
            }
            if (secondDown == null) {
                onTap(up.position)
                return@awaitEachGesture
            }
            if ((secondDown.position - up.position).getDistance() > doubleTapSlop) {
                // too far from the first tap: it was a regular tap, this touch starts a new sequence
                onTap(up.position)
                down = secondDown
                continue
            }

            handleSecondTouch(
                down = secondDown,
                touchSlop = touchSlop,
                onDoubleTap = onDoubleTap,
                onZoomDragStart = onZoomDragStart,
                onZoomDrag = onZoomDrag,
                onZoomDragEnd = onZoomDragEnd,
            )
            return@awaitEachGesture
        }
    }
}

/** Waits for the touch to be released. Returns null if it is not a tap (moved, long press, multi-touch, consumed) */
private suspend fun AwaitPointerEventScope.awaitTapUp(
    down: PointerInputChange,
    touchSlop: Float
): PointerInputChange? {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        if (event.changes.count { it.pressed } > 1) return null
        val change = event.changes.firstOrNull { it.id == down.id } ?: return null
        if (change.isConsumed) return null
        if ((change.position - down.position).getDistance() > touchSlop) return null

        if (!change.pressed) {
            val duration = change.uptimeMillis - down.uptimeMillis
            return if (duration > viewConfiguration.longPressTimeoutMillis) null else change
        }
        if (change.uptimeMillis - down.uptimeMillis > viewConfiguration.longPressTimeoutMillis) return null
    }
}

private suspend fun AwaitPointerEventScope.awaitNextDown(): PointerInputChange {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val down = event.changes.firstOrNull { it.changedToDown() }
        if (down != null) return down
    }
}

private suspend fun AwaitPointerEventScope.handleSecondTouch(
    down: PointerInputChange,
    touchSlop: Float,
    onDoubleTap: (Offset) -> Unit,
    onZoomDragStart: (Offset) -> Unit,
    onZoomDrag: (deltaY: Float) -> Unit,
    onZoomDragEnd: () -> Unit,
) {
    var dragging = false
    var lastPosition = down.position
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: return
            if (event.changes.count { it.pressed } > 1) return
            if (change.isConsumed && !dragging) return

            if (!dragging) {
                if (!change.pressed) {
                    onDoubleTap(down.position)
                    return
                }
                if ((change.position - down.position).getDistance() > touchSlop) {
                    dragging = true
                    lastPosition = change.position
                    onZoomDragStart(down.position)
                    event.changes.forEach { it.consume() }
                }
            } else {
                if (change.pressed) {
                    val deltaY = change.position.y - lastPosition.y
                    lastPosition = change.position
                    if (deltaY != 0f) onZoomDrag(deltaY)
                }
                event.changes.forEach { it.consume() }
                if (!change.pressed) return
            }
        }
    } finally {
        if (dragging) onZoomDragEnd()
    }
}
