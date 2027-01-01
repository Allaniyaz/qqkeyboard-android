package com.shagalalab.qqkeyboard.keyboard.compose

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import com.shagalalab.qqkeyboard.keyboard.model.KeyData
import com.shagalalab.qqkeyboard.keyboard.model.KeyType
import com.shagalalab.qqkeyboard.keyboard.theme.KeyboardDimensions
import com.shagalalab.qqkeyboard.keyboard.theme.LocalKeyboardColors
import com.shagalalab.qqkeyboard.keyboard.utils.KeyPoint
import kotlin.math.hypot

private const val TRAIL_ALPHA = 0.35f

/** How far, in keys, the finger has to get from where it touched down to start a swipe. */
private const val MIN_SWIPE_DISTANCE = 0.75f

/** Where the letter keys are. Null where words cannot be swiped. */
val LocalSwipeKeys = staticCompositionLocalOf<SwipeKeys?> { null }

/** Collects the positions of the letter keys as they are laid out. */
class SwipeKeys {
    private val touchAreas = mutableMapOf<Char, LayoutCoordinates>()
    private val drawnKeys = mutableMapOf<Char, LayoutCoordinates>()
    private var layer: LayoutCoordinates? = null

    fun onLayerPlaced(coordinates: LayoutCoordinates) {
        layer = coordinates
    }

    fun onTouchAreaPlaced(letter: Char, coordinates: LayoutCoordinates) {
        touchAreas[letter] = coordinates
    }

    fun onDrawnKeyPlaced(letter: Char, coordinates: LayoutCoordinates) {
        drawnKeys[letter] = coordinates
    }

    fun onRemoved(letter: Char) {
        touchAreas.remove(letter)
        drawnKeys.remove(letter)
    }

    fun touchAreas(): Collection<Rect> = boundsInLayer(touchAreas).values

    fun centers(): Map<Char, Offset> = boundsInLayer(drawnKeys).mapValues { it.value.center }

    private fun boundsInLayer(keys: Map<Char, LayoutCoordinates>): Map<Char, Rect> {
        val layer = layer?.takeIf { it.isAttached } ?: return emptyMap()
        return keys.filterValues { it.isAttached }.mapValues { layer.localBoundingBoxOf(it.value) }
    }
}

/** The letter typed by this key if a swipe can pass through it. */
fun KeyData.swipeLetter(): Char? =
    code.singleOrNull()?.takeIf { keyType == KeyType.CHARACTER && it.isLetter() }

/**
 * Lets words be typed by sliding a finger over the letter keys inside [content].
 *
 * A key already gives up on a press when the finger slides off it, and that is the moment a swipe
 * begins, so typing by tapping is not affected.
 *
 * @param onSwipe receives the path of the finger and the centres of the letter keys
 */
@Composable
fun SwipeTypingArea(
    enabled: Boolean,
    onSwipe: (path: List<KeyPoint>, keys: Map<Char, KeyPoint>) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val keys = remember { SwipeKeys() }
    val trail = remember { mutableStateListOf<Offset>() }
    val currentOnSwipe by rememberUpdatedState(onSwipe)
    val trailColor = LocalKeyboardColors.current.keyContent.copy(alpha = TRAIL_ALPHA)

    val swipeModifier = if (enabled) {
        Modifier
            .onPlaced(keys::onLayerPlaced)
            .drawWithContent {
                drawContent()
                if (trail.size > 1) {
                    val path = Path().apply {
                        moveTo(trail.first().x, trail.first().y)
                        trail.forEach { lineTo(it.x, it.y) }
                    }
                    val stroke = Stroke(
                        width = KeyboardDimensions.swipeTrailWidth.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    drawPath(path, trailColor, style = stroke)
                }
            }
            .pointerInput(keys) {
                awaitEachGesture {
                    try {
                        if (trackSwipe(keys, trail)) {
                            val cell = keys.touchAreas().gridCell()
                            currentOnSwipe(
                                trail.map { it.inCells(cell) },
                                keys.centers().mapValues { it.value.inCells(cell) },
                            )
                        }
                    } finally {
                        trail.clear()
                    }
                }
            }
    } else Modifier

    CompositionLocalProvider(LocalSwipeKeys provides keys.takeIf { enabled }) {
        Box(modifier.then(swipeModifier)) { content() }
    }
}

/**
 * Follows one finger and adds its path to [trail] once it is swiping. Returns whether it did and
 * was then lifted.
 *
 * Events are taken before the keys get them, and consumed during a swipe, which makes the key
 * under the finger drop the press.
 */
private suspend fun AwaitPointerEventScope.trackSwipe(
    keys: SwipeKeys,
    trail: MutableList<Offset>,
): Boolean {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    val touchAreas = keys.touchAreas()
    val firstKey = touchAreas.firstOrNull { it.contains(down.position) } ?: return false
    val cell = touchAreas.gridCell()
    val path = mutableListOf(down.position)

    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == down.id } ?: return false
        if (trail.isEmpty()) {
            // A second finger means fast typing with both thumbs, and a long hold belongs to the
            // key: it may have opened the letter's alternates.
            val isHeld = change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
            if (!change.pressed || isHeld || event.changes.size > 1) return false
            path += change.positions()
            val moved = (change.position - down.position).inCells(cell)
            if (firstKey.contains(change.position) || hypot(moved.x, moved.y) < MIN_SWIPE_DISTANCE) continue
            trail += path
        } else {
            trail += change.positions()
        }
        event.changes.forEach { it.consume() }
        if (!change.pressed) return true
    }
}

/** Where the finger has been since the last event; the system may report several moves at once. */
private fun PointerInputChange.positions(): List<Offset> = historical.map { it.position } + position

/**
 * The size of one key with the gaps around it. Keys at the ends of a row have a wider touch area,
 * and those in the outer rows a lower one, hence the narrowest and the highest.
 */
private fun Collection<Rect>.gridCell(): Size = Size(minOf { it.width }, maxOf { it.height })

private fun Offset.inCells(cell: Size) = KeyPoint(x / cell.width, y / cell.height)
