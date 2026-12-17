package com.adamsbuilds.valflix.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A menu's list of buttons that scrolls when it's taller than [maxHeight], always cut at the end of a
 * whole button (never half a bubble showing), with a pulsing arrow above and below, in the middle,
 * whenever there's more that way. Moving through it scrolls a whole button at a time.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MenuScroll(
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    spacing: Dp = 10.dp,
    content: @Composable () -> Unit,
) {
    val state = rememberScrollState()
    val density = LocalDensity.current
    val gapPx = with(density) { spacing.roundToPx() }
    val maxPx = with(density) { maxHeight.roundToPx() }
    // Where each item starts and ends inside the list, from the last layout.
    val tops = remember { IntArray(200) }
    val bottoms = remember { IntArray(200) }
    var count by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    val scrolls = total > maxPx
    // The window: as many whole items as fit.
    val window = if (!scrolls) total else (0 until count).map { bottoms[it] }.filter { it <= maxPx }.maxOrNull() ?: maxPx

    // Following focus moves the window to whole items: the top always lines up with an item's top.
    val spec = remember(state) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                val needed = when {
                    offset < 0f -> offset
                    offset + size > containerSize -> offset + size - containerSize
                    else -> 0f
                }
                if (needed == 0f) return 0f
                val cur = state.value
                val want = cur + needed
                val starts = (0 until count).map { tops[it] }
                val target = if (needed > 0) starts.firstOrNull { it >= want - 0.5f } ?: state.maxValue
                else starts.lastOrNull { it <= want + 0.5f } ?: 0
                return (target.coerceIn(0, state.maxValue) - cur).toFloat()
            }
        }
    }
    val pulse = rememberInfiniteTransition(label = "menuArrows")
    val a by pulse.animateFloat(0.35f, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "a")

    // The arrows sit in their own strips above and below the list (always there when it scrolls, so the
    // menu doesn't jump), centred across the menu.
    val strip = 22.dp
    Box(modifier) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides spec) {
            Box(
                Modifier.padding(vertical = if (scrolls) strip else 0.dp)
                    .heightIn(max = with(density) { (if (total == 0) maxPx else window).toDp() })
                    .verticalScroll(state),
            ) {
                Layout(content = content) { measurables, constraints ->
                    val ps = measurables.map { it.measure(constraints.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity)) }
                    var y = 0
                    ps.forEachIndexed { i, p ->
                        if (i < tops.size) { tops[i] = y; bottoms[i] = y + p.height }
                        y += p.height + if (i < ps.lastIndex) gapPx else 0
                    }
                    if (count != ps.size) count = ps.size
                    if (total != y) total = y
                    val w = ps.maxOfOrNull { it.width } ?: 0
                    layout(maxOf(w, constraints.minWidth), y) {
                        var yy = 0
                        ps.forEach { p -> p.place(0, yy); yy += p.height + gapPx }
                    }
                }
            }
        }
        if (scrolls) {
            // By what's actually showing: the window lines up with whole buttons, so at the end it can sit a
            // few pixels short of the very bottom while the last button is fully in view.
            val lastBottom = if (count > 0) bottoms[(count - 1).coerceAtMost(bottoms.lastIndex)] else 0
            val moreBelow = lastBottom > state.value + state.viewportSize + 2
            Arrow(Icons.Filled.KeyboardArrowUp, visible = state.value > 2, alpha = a, modifier = Modifier.align(Alignment.TopCenter))
            Arrow(Icons.Filled.KeyboardArrowDown, visible = moreBelow, alpha = a, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun Arrow(icon: androidx.compose.ui.graphics.vector.ImageVector, visible: Boolean, alpha: Float, modifier: Modifier) {
    Box(modifier.height(22.dp), contentAlignment = Alignment.Center) {
        if (visible) Icon(icon, null, tint = VF.Text, modifier = Modifier.size(26.dp).alpha(alpha))
    }
}
