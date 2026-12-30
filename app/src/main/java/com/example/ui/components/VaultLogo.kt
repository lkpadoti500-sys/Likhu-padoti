package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Geometric octagonal obsidian vault shield emblem rendered crisply via Compose Canvas.
 */
@Composable
fun VaultLogoMark(
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
    accentColor: Color = MaterialTheme.colorScheme.primary,
    borderColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
    contentDesc: String? = null
) {
    val semanticsModifier = if (contentDesc != null) {
        modifier.semantics { contentDescription = contentDesc }
    } else {
        modifier
    }
    Canvas(modifier = semanticsModifier.size(size)) {
        val radius = this.size.minDimension / 2f
        val center = Offset(radius, radius)

        fun octagon(r: Float): Path {
            val path = Path()
            for (i in 0 until 8) {
                val angle = (PI / 8.0) + i * (PI / 4.0)
                val x = center.x + (r * cos(angle)).toFloat()
                val y = center.y + (r * sin(angle)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            return path
        }

        drawPath(
            path = octagon(radius * 0.92f),
            color = accentColor.copy(alpha = 0.14f)
        )
        drawPath(
            path = octagon(radius * 0.92f),
            color = borderColor,
            style = Stroke(width = radius * 0.10f)
        )
        drawPath(
            path = octagon(radius * 0.66f),
            color = accentColor.copy(alpha = 0.45f),
            style = Stroke(width = radius * 0.06f)
        )

        // Precision keyhole aperture
        drawCircle(
            color = accentColor,
            radius = radius * 0.19f,
            center = Offset(center.x, center.y - radius * 0.10f)
        )
        drawLine(
            color = accentColor,
            start = Offset(center.x, center.y + radius * 0.02f),
            end = Offset(center.x, center.y + radius * 0.30f),
            strokeWidth = radius * 0.15f,
            cap = StrokeCap.Round
        )
    }
}
