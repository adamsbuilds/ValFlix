package com.adamsbuilds.valflix.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Loading page: shown whenever Autoplay finds a source and the player opens, in place
 * of the source list and its "trying source…" popup, until the video's first frame. The title's
 * backdrop with the app's usual shading, its name and a line under it, and a thin bar sliding along.
 * OK (or a tap) stops Autoplay and shows the source list ([onChoose]); Back cancels, as everywhere.
 */
@Composable
fun LoadingPage(backdropUrl: String?, title: String, line: String, onChoose: (() -> Unit)?, modifier: Modifier = Modifier,
    /** What's taking the time ("Waiting for TorBox…"), in place of "Loading…". */
    waiting: String? = null) {
    val l = LocalLayout.current
    val context = LocalContext.current
    val still = remember {
        runCatching {
            android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val moving = rememberInfiniteTransition(label = "loading")
    val slide by moving.animateFloat(
        initialValue = -0.35f, targetValue = 1.1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing)), label = "loading bar",
    )
    val breathe by moving.animateFloat(
        initialValue = 0.75f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Reverse), label = "loading text",
    )
    Box(
        modifier.fillMaxSize().background(VF.Bg)
            .focusRequester(focus).focusable()
            .onKeyEvent { e ->
                val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                if (ok && onChoose != null) { if (e.type == KeyEventType.KeyUp) onChoose(); true } else false
            }
            .clickable(enabled = onChoose != null, indication = null, interactionSource = remember { MutableInteractionSource() }) { onChoose?.invoke() },
    ) {
        BackdropLayer(backdropUrl, dim = 0.35f)
        Column(
            Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = l.edge * 2),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, color = VF.Text, fontSize = l.pageTitle * 1.25f, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            if (line.isNotBlank()) Text(line, color = VF.TextDim, fontSize = l.body, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Box(Modifier.padding(top = 18.dp).width(240.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(VF.Glass)) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val segment = maxWidth * 0.3f
                    Box(
                        Modifier.offset(x = maxWidth * (if (still) 0.35f else slide)).width(segment).height(4.dp)
                            .clip(RoundedCornerShape(2.dp)).background(VF.Accent),
                    )
                }
            }
            Text(waiting ?: "Loading…", color = VF.TextDim, fontSize = l.meta,
                modifier = Modifier.padding(top = 6.dp).graphicsLayer { alpha = if (still) 1f else breathe })
        }
        if (onChoose != null) Text(
            (if (l.isPhone) "Tap to choose a source yourself" else "Press OK to choose a source yourself") + "  ·  Back to cancel",
            color = VF.TextDim, fontSize = l.small, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = l.edge).padding(bottom = l.safeV + 16.dp),
        )
    }
}
