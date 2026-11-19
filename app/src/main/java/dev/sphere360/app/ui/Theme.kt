package dev.sphere360.app.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val Fallback = darkColorScheme(
    primary = Color(0xFF7FD3FF),
    onPrimary = Color(0xFF00344A),
    secondary = Color(0xFFB4C9D8),
    background = Color(0xFF0B1118),
    surface = Color(0xFF111A23),
    surfaceVariant = Color(0xFF1C2A36),
)

@Composable
fun SphereTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dynamicDarkColorScheme(ctx) else Fallback
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Small phone outline used on the capture buttons (portrait or landscape). */
@Composable
fun PhoneGlyph(landscape: Boolean, color: Color, size: Dp = 56.dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val long = this.size.minDimension * 0.9f
        val short = long * 0.5f
        val w = if (landscape) long else short
        val h = if (landscape) short else long
        val tl = Offset((this.size.width - w) / 2, (this.size.height - h) / 2)
        val stroke = this.size.minDimension * 0.06f
        drawRoundRect(color, tl, Size(w, h), CornerRadius(stroke * 2.5f), style = Stroke(stroke))
        // camera lens dot
        val lens = if (landscape) Offset(tl.x + stroke * 3, tl.y + stroke * 3) else Offset(tl.x + stroke * 3, tl.y + stroke * 3)
        drawCircle(color, stroke * 0.9f, lens)
        // rotation arc hint
        drawArc(
            color.copy(alpha = 0.6f), startAngle = 200f, sweepAngle = 140f, useCenter = false,
            topLeft = Offset(this.size.width * 0.02f, this.size.height * 0.02f),
            size = Size(this.size.width * 0.96f, this.size.height * 0.96f), style = Stroke(stroke * 0.6f)
        )
    }
}
