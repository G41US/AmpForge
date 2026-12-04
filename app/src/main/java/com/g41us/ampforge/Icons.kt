package com.g41us.ampforge

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/** Thin, rounded line icons in the style of SF Symbols. */
object Icons {
    private fun icon(name: String, fill: Boolean = false, width: Float = 1.8f, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            if (fill) path(fill = SolidColor(Color.White), pathBuilder = block)
            else path(stroke = SolidColor(Color.White), strokeLineWidth = width, strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round, pathBuilder = block)
        }.build()

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, true, true, cx + r, cy)
        arcTo(r, r, 0f, true, true, cx - r, cy)
        close()
    }

    private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float) {
        moveTo(l + rad, t); lineTo(r - rad, t); arcTo(rad, rad, 0f, false, true, r, t + rad)
        lineTo(r, b - rad); arcTo(rad, rad, 0f, false, true, r - rad, b)
        lineTo(l + rad, b); arcTo(rad, rad, 0f, false, true, l, b - rad)
        lineTo(l, t + rad); arcTo(rad, rad, 0f, false, true, l + rad, t); close()
    }

    /** slider.horizontal.3 */
    val rig = icon("rig") {
        moveTo(3f, 6f); lineTo(12f, 6f); moveTo(18f, 6f); lineTo(21f, 6f); circle(15f, 6f, 2.4f)
        moveTo(3f, 12f); lineTo(6f, 12f); moveTo(12f, 12f); lineTo(21f, 12f); circle(9f, 12f, 2.4f)
        moveTo(3f, 18f); lineTo(14f, 18f); moveTo(20f, 18f); lineTo(21f, 18f); circle(17f, 18f, 2.4f)
    }

    /** tuningfork */
    val tuner = icon("tuner") {
        moveTo(8f, 2.5f); lineTo(8f, 10f); curveTo(8f, 13f, 10f, 14.5f, 12f, 14.5f)
        curveTo(14f, 14.5f, 16f, 13f, 16f, 10f); lineTo(16f, 2.5f)
        moveTo(12f, 14.5f); lineTo(12f, 21.5f)
    }

    /** square.stack */
    val presets = icon("presets") {
        roundRect(4f, 8f, 20f, 21f, 3f)
        moveTo(6.5f, 5f); lineTo(17.5f, 5f)
        moveTo(9f, 2.2f); lineTo(15f, 2.2f)
    }

    /** gearshape */
    val settings = icon("settings") {
        val teeth = 8
        for (i in 0 until teeth * 2) {
            val a = Math.PI * 2 * i / (teeth * 2) - Math.PI / 2
            val r = if (i % 2 == 0) 9.6f else 7.6f
            val x = 12f + (r * cos(a)).toFloat(); val y = 12f + (r * sin(a)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
        circle(12f, 12f, 3.2f)
    }

    /** music.note.list style: two beamed notes */
    val backing = icon("backing") {
        moveTo(9f, 17.5f); lineTo(9f, 5.5f); lineTo(19f, 3.5f); lineTo(19f, 15.5f)
        moveTo(9f, 9f); lineTo(19f, 7f)
        circle(6.6f, 17.6f, 2.4f)
        circle(16.6f, 15.6f, 2.4f)
    }

    val search = icon("search", width = 2f) {
        circle(10.5f, 10.5f, 6f)
        moveTo(15f, 15f); lineTo(20f, 20f)
    }

    val restart = icon("restart", width = 2f) {
        moveTo(5.5f, 12f); arcTo(6.5f, 6.5f, 0f, true, true, 8f, 17f)
        moveTo(5.5f, 7.5f); lineTo(5.5f, 12f); lineTo(10f, 12f)
    }

    /** square.and.arrow.up */
    val share = icon("share") {
        moveTo(12f, 3.5f); lineTo(12f, 14.5f); moveTo(8f, 7.5f); lineTo(12f, 3.5f); lineTo(16f, 7.5f)
        moveTo(8.5f, 10f); lineTo(6.5f, 10f); lineTo(6.5f, 20.5f); lineTo(17.5f, 20.5f); lineTo(17.5f, 10f); lineTo(15.5f, 10f)
    }

    val play = icon("play", fill = true) { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }

    val close = icon("close", width = 2f) { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }

    /** video */
    val camera = icon("camera") {
        roundRect(2.5f, 6.5f, 15.5f, 17.5f, 2.5f)
        moveTo(15.5f, 10.5f); lineTo(21.5f, 7f); lineTo(21.5f, 17f); lineTo(15.5f, 13.5f)
    }

    /** music.mic: stage */
    val stage = icon("stage") {
        circle(15f, 8f, 4.5f)
        moveTo(12f, 11f); lineTo(4f, 19.5f); lineTo(5.5f, 21f); lineTo(13.5f, 12.5f)
    }

    val power = icon("power", width = 2.2f) {
        moveTo(12f, 3f); lineTo(12f, 11f)
        moveTo(7.2f, 5.8f); arcTo(8f, 8f, 0f, true, false, 16.8f, 5.8f)
    }

    val plus = icon("plus", width = 2f) { moveTo(12f, 5f); lineTo(12f, 19f); moveTo(5f, 12f); lineTo(19f, 12f) }
    val check = icon("check", width = 2.2f) { moveTo(5f, 12.5f); lineTo(10f, 17.5f); lineTo(19f, 7f) }
    val chevron = icon("chevron", width = 2f) { moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f) }
    val trash = icon("trash") {
        moveTo(4f, 6.5f); lineTo(20f, 6.5f); moveTo(9.5f, 6.5f); lineTo(9.5f, 4f); lineTo(14.5f, 4f); lineTo(14.5f, 6.5f)
        moveTo(6f, 6.5f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 6.5f)
    }
    val folder = icon("folder") {
        moveTo(3f, 7f); lineTo(3f, 18f); curveTo(3f, 19f, 4f, 20f, 5f, 20f); lineTo(19f, 20f); curveTo(20f, 20f, 21f, 19f, 21f, 18f)
        lineTo(21f, 9f); curveTo(21f, 8f, 20f, 7f, 19f, 7f); lineTo(11f, 7f); lineTo(9f, 4.5f); lineTo(5f, 4.5f)
        curveTo(4f, 4.5f, 3f, 5.5f, 3f, 7f); close()
    }
    val cable = icon("cable") {
        moveTo(12f, 21f); lineTo(12f, 15f); roundRect(8f, 9f, 16f, 15f, 2f); moveTo(10f, 9f); lineTo(10f, 4f); moveTo(14f, 9f); lineTo(14f, 4f)
    }
    val headphones = icon("headphones") {
        moveTo(4f, 15f); lineTo(4f, 12f); arcTo(8f, 8f, 0f, false, true, 20f, 12f); lineTo(20f, 15f)
        roundRect(3.5f, 14f, 8f, 20.5f, 2f); roundRect(16f, 14f, 20.5f, 20.5f, 2f)
    }
    val warning = icon("warning") {
        moveTo(12f, 3.5f); lineTo(21.5f, 20f); lineTo(2.5f, 20f); close(); moveTo(12f, 10f); lineTo(12f, 14f); moveTo(12f, 17.2f); lineTo(12f, 17.3f)
    }
    val update = icon("update") {
        moveTo(12f, 4f); lineTo(12f, 15f); moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f); moveTo(5f, 20f); lineTo(19f, 20f)
    }
}
