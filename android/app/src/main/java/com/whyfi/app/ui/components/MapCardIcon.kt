package com.whyfi.app.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * A folded map card — the "show on the map" action for device rows. Drawn,
 * not an emoji: the only map emoji is a world globe, which reads wrong
 * (user, 2026-12-22: "no world, better a map card"). Stroke-only, so the
 * render site tints it with the theme's on-surface variant.
 */
val MapCardIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "MapCard",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // The folded card: three panels zig-zagging, like a road map.
            moveTo(3.5f, 5.6f)
            lineTo(9f, 3.2f)
            lineTo(15f, 5.6f)
            lineTo(20.5f, 3.2f)
            lineTo(20.5f, 18.4f)
            lineTo(15f, 20.8f)
            lineTo(9f, 18.4f)
            lineTo(3.5f, 20.8f)
            close()
            // The two fold lines.
            moveTo(9f, 3.2f)
            lineTo(9f, 18.4f)
            moveTo(15f, 5.6f)
            lineTo(15f, 20.8f)
        }
    }.build()
}
