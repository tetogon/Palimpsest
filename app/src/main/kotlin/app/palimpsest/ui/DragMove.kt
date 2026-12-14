package app.palimpsest.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.palimpsest.ffi.Folder
import kotlin.math.roundToInt

/** What a long press and a drag carries over the list. */
sealed interface Carried {
    val label: String

    data class Notes(val ids: List<String>, override val label: String) : Carried

    data class FolderItem(val id: String, override val label: String) : Carried
}

/** The drop target that takes things out of every folder ("All notes"). */
const val TOP_LEVEL = ""

/**
 * Dragging notes and folders onto folders. Targets report where they are on screen; the
 * one under the finger, if it may take what is carried, is [hover].
 */
@Stable
class DragMove {
    var carried by mutableStateOf<Carried?>(null)
        private set
    var pos by mutableStateOf(Offset.Zero)
        private set
    var hover by mutableStateOf<String?>(null)
        private set
    internal val targets = mutableMapOf<String, Rect>()
    var accepts: (Carried, String) -> Boolean = { _, _ -> true }
    var onHover: () -> Unit = {}

    fun start(c: Carried, at: Offset) {
        carried = c
        pos = at
        update()
    }

    fun move(by: Offset) {
        pos += by
        update()
    }

    private fun update() {
        val c = carried ?: return
        val found = targets.entries.firstOrNull { (k, r) -> r.contains(pos) && accepts(c, k) }?.key
        if (found != hover) {
            hover = found
            if (found != null) onHover()
        }
    }

    /** What was carried and where it was dropped, if onto a target. */
    fun end(): Pair<Carried, String>? {
        val c = carried
        val h = hover
        carried = null
        hover = null
        return if (c != null && h != null) c to h else null
    }

    fun cancel() {
        carried = null
        hover = null
    }
}

/** Folder [target] (or [TOP_LEVEL]) takes drops here while this is on screen. */
@Composable
fun Modifier.dropTarget(drag: DragMove, target: String): Modifier {
    DisposableEffect(drag, target) { onDispose { drag.targets.remove(target) } }
    return onGloballyPositioned { drag.targets[target] = it.boundsInRoot() }
}

/** A target lifts a little while something is held over it. */
@Composable
fun Modifier.dropLift(hot: Boolean): Modifier {
    val scale by animateFloatAsState(if (hot) 1.06f else 1f, label = "drop")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/**
 * Tap: [onTap]. Long press: [onHold] at once (selects, or offers to edit when [holdOnRelease]),
 * and if the finger then moves, what [carry] gives is dragged until it is dropped on a target
 * ([onDrop]).
 */
@Composable
fun Modifier.carryable(
    drag: DragMove,
    key: Any,
    onTap: () -> Unit,
    onHold: () -> Unit,
    carry: () -> Carried?,
    onDrop: (Carried, String) -> Unit,
    holdOnRelease: Boolean = false,
): Modifier {
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val take by rememberUpdatedState(carry)
    val drop by rememberUpdatedState(onDrop)
    val haptic = LocalHapticFeedback.current
    val slop = with(LocalDensity.current) { 12.dp.toPx() }
    val state = remember { CarryState() }
    return this
        .onGloballyPositioned { state.bounds = it.boundsInRoot() }
        .pointerInput(key) { detectTapGestures(onTap = { tap() }) }
        .pointerInput(key) {
            detectDragGesturesAfterLongPress(
                onDragStart = { at ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    state.start = state.bounds.topLeft + at
                    state.moved = Offset.Zero
                    state.carrying = false
                    if (!holdOnRelease) hold()
                },
                onDrag = { change, amount ->
                    change.consume()
                    state.moved += amount
                    if (state.carrying) {
                        drag.move(amount)
                    } else if (state.moved.getDistance() > slop) {
                        val c = take()
                        if (c != null) {
                            state.carrying = true
                            drag.start(c, state.start + state.moved)
                        }
                    }
                },
                onDragEnd = {
                    if (state.carrying) {
                        drag.end()?.let { (c, target) -> drop(c, target) }
                    } else if (holdOnRelease) {
                        hold()
                    }
                    state.carrying = false
                },
                onDragCancel = {
                    if (state.carrying) drag.cancel()
                    state.carrying = false
                },
            )
        }
}

private class CarryState {
    var bounds = Rect.Zero
    var start = Offset.Zero
    var moved = Offset.Zero
    var carrying = false
}

/** True if [target] may take [c]: a folder not into itself, inside itself, or where it is. */
fun canDrop(c: Carried, target: String, folders: List<Folder>): Boolean = when (c) {
    is Carried.Notes -> true
    is Carried.FolderItem -> {
        val me = folders.firstOrNull { it.folderId == c.id }
        val parent = me?.parentId ?: TOP_LEVEL
        if (target == c.id || target == parent) {
            false
        } else {
            // Not into one of its own subfolders.
            var at: String? = target.takeIf { it != TOP_LEVEL }
            var inside = false
            var steps = 0
            while (at != null && steps++ < 64) {
                if (at == c.id) { inside = true; break }
                at = folders.firstOrNull { it.folderId == at }?.parentId
            }
            !inside
        }
    }
}

/** What is being carried, under the finger and a little above it so it stays visible. */
@Composable
fun DragGhost(drag: DragMove, origin: Offset) {
    val c = drag.carried ?: return
    val density = LocalDensity.current
    val lift = with(density) { Offset(28.dp.toPx(), 76.dp.toPx()) }
    val at = drag.pos - origin - lift
    val hot = drag.hover != null
    val colors = MaterialTheme.colorScheme
    Box(Modifier.offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (hot) colors.primary else colors.inverseSurface,
            contentColor = if (hot) colors.onPrimary else colors.inverseOnSurface,
            shadowElevation = 12.dp,
            modifier = Modifier.graphicsLayer { rotationZ = -3f },
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp).sizeIn(maxWidth = 240.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (c is Carried.FolderItem) FolderIcon else Icons.Filled.Edit, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(c.label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (c is Carried.Notes && c.ids.size > 1) {
                    Spacer(Modifier.width(8.dp))
                    Surface(shape = CircleShape, color = if (hot) colors.onPrimary else colors.primary, contentColor = if (hot) colors.primary else colors.onPrimary) {
                        Text("${c.ids.size}", Modifier.padding(horizontal = 7.dp, vertical = 1.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
