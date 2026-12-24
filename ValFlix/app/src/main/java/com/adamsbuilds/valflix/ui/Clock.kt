package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The time and, on a 12-hour clock, "AM" or "PM" after it. */
fun clockText(ms: Long, hours24: Boolean, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Pair<String, String> {
    fun f(p: String) = java.text.SimpleDateFormat(p, java.util.Locale.US).apply { timeZone = zone }.format(java.util.Date(ms))
    return if (hours24) f("HH:mm") to "" else f("h:mm") to f("a")
}

/** Settings › Appearance › Clock: the time in thin figures, by the device's 12 or 24-hour setting. */
@Composable
fun Clock(modifier: Modifier = Modifier, size: TextUnit = 26.sp) {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000 - now % 60_000 + 50)
        }
    }
    val (time, half) = clockText(now, android.text.format.DateFormat.is24HourFormat(context))
    // Readable over any artwork.
    val style = TextStyle(
        fontFamily = remember { FontFamily(android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)) },
        fontFeatureSettings = "tnum", shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(0f, 1f), 6f),
    )
    Row(modifier) {
        Text(time, color = Color.White, fontSize = size, style = style, maxLines = 1, modifier = Modifier.alignByBaseline())
        if (half.isNotEmpty()) Text(half, color = Color.White.copy(alpha = 0.8f), fontSize = size * 0.5f, fontWeight = FontWeight.Medium, style = style, maxLines = 1,
            modifier = Modifier.alignByBaseline().padding(start = 5.dp))
    }
}
