package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.camera.LiveHistogramData
import com.example.ui.theme.ClippingAlertRed
import com.example.ui.theme.ClippingAmber
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.LavenderDeep
import com.example.ui.theme.LavenderPrimary
import com.example.ui.theme.ObsidianGlass
import com.example.ui.theme.ObsidianGlassElevated
import java.util.Locale

@Composable
fun GlassPill(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    cornerRadius: Dp = 20.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val bgColor = if (highlighted) {
        LavenderDeep.copy(alpha = 0.24f)
    } else {
        ObsidianGlass
    }
    val borderColor = if (highlighted) {
        LavenderPrimary.copy(alpha = 0.65f)
    } else {
        GlassBorderSubtle
    }
    Surface(
        modifier = modifier
            .then(
                if (onClick != null) {
                    Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(cornerRadius))
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                }
            ),
        shape = RoundedCornerShape(cornerRadius),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@Composable
fun GlassSurfaceCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(cornerRadius),
        color = ObsidianGlassElevated,
        border = BorderStroke(1.dp, GlassBorder),
        tonalElevation = 0.dp
    ) {
        content()
    }
}

@Composable
fun LiveHistogramPanel(
    histogram: LiveHistogramData,
    modifier: Modifier = Modifier
) {
    val isClipping = histogram.clippedHighlightPercent > 0.5f
    val clipColor = when {
        histogram.clippedHighlightPercent > 2.5f -> ClippingAlertRed
        isClipping -> ClippingAmber
        else -> LavenderPrimary
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = ObsidianGlass,
        border = BorderStroke(1.dp, GlassBorderSubtle)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(Locale.US, "DR %.1f EV", histogram.dynamicRangeStops),
                    style = MaterialTheme.typography.labelSmall,
                    color = InkSecondary
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(clipColor)
                    )
                    Text(
                        text = if (isClipping) {
                            String.format(Locale.US, "%.1f%%", histogram.clippedHighlightPercent)
                        } else {
                            "NO CLIP"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = if (isClipping) clipColor else InkPrimary
                    )
                }
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
            ) {
                val w = size.width
                val h = size.height
                val bins = histogram.luminanceBins
                if (bins.isEmpty()) return@Canvas

                val stepX = w / (bins.size - 1).coerceAtLeast(1)

                // Subtle reference grid
                drawLine(
                    color = Color.White.copy(alpha = 0.08f),
                    start = Offset(w * 0.5f, 0f),
                    end = Offset(w * 0.5f, h),
                    strokeWidth = 1f
                )

                // Fill path for luminance
                val fillPath = Path().apply {
                    moveTo(0f, h)
                    for (i in bins.indices) {
                        val x = i * stepX
                        val y = h - (bins[i].coerceIn(0f, 1f) * (h - 2f))
                        lineTo(x, y)
                    }
                    lineTo(w, h)
                    close()
                }
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            LavenderPrimary.copy(alpha = 0.42f),
                            LavenderDeep.copy(alpha = 0.06f)
                        )
                    )
                )

                // Subtle R/G/B channel curves
                drawChannelStroke(histogram.redBins, Color(0x99F28B82), w, h)
                drawChannelStroke(histogram.greenBins, Color(0x9981C995), w, h)
                drawChannelStroke(histogram.blueBins, Color(0x998AB4F8), w, h)

                // Crisp luminance top stroke
                val lumStroke = Path().apply {
                    for (i in bins.indices) {
                        val x = i * stepX
                        val y = h - (bins[i].coerceIn(0f, 1f) * (h - 2f))
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(
                    path = lumStroke,
                    color = LavenderPrimary,
                    style = Stroke(width = 1.6f, cap = StrokeCap.Round)
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawChannelStroke(
    bins: FloatArray,
    color: Color,
    w: Float,
    h: Float
) {
    if (bins.isEmpty()) return
    val stepX = w / (bins.size - 1).coerceAtLeast(1)
    val path = Path().apply {
        for (i in bins.indices) {
            val x = i * stepX
            val y = h - (bins[i].coerceIn(0f, 1f) * (h - 2f))
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }
    drawPath(path = path, color = color, style = Stroke(width = 1.0f))
}
