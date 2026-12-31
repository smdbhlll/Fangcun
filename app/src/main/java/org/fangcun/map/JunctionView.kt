package org.fangcun.map

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.ViewOutlineProvider
import kotlin.math.cos
import kotlin.math.sin

/** Forward is up. Branches come from the provider, the arrow follows the chosen road. */
internal class JunctionView(
    private val ui: Ui,
    private val junction: Junction,
    action: String,
    private val onBanner: Boolean = false
) : View(ui) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val line = Path()
    private val surfaceColor get() = if (onBanner) 0xFFF7FBFA.toInt() else ui.paper
    private val branchColor get() = if (onBanner) 0xFFC5D5D2.toInt() else ui.color(0xc5d5d2, 0x3c5858)
    private val routeColor get() = if (onBanner) ui.jade else ui.accent

    init {
        contentDescription = "路口示意 · $action"
        background = ui.shape(surfaceColor, 14)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.translate(width / 2f, height / 2f)
        val scale = minOf(width, height) / 100f
        canvas.scale(scale, scale)
        paint.style = Paint.Style.STROKE
        paint.color = branchColor
        paint.strokeWidth = 11.5f
        canvas.drawLine(0f, 0f, 0f, 40f, paint)
        for (bearing in junction.branches) {
            val angle = Math.toRadians(bearing.toDouble())
            canvas.drawLine(0f, 0f, 40f * sin(angle).toFloat(), -40f * cos(angle).toFloat(), paint)
        }
        line.rewind()
        val uTurn = kotlin.math.abs(junction.turn) >= 155
        if (uTurn) {
            val side = if (junction.turn > 0) 1f else -1f
            line.moveTo(-16f * side, 40f)
            line.lineTo(-16f * side, -10f)
            line.cubicTo(-16f * side, -38f, 16f * side, -38f, 16f * side, -10f)
            line.lineTo(16f * side, 14f)
            paint.color = surfaceColor
            paint.strokeWidth = 13f
            canvas.drawPath(line, paint)
            paint.color = routeColor
            paint.strokeWidth = 8f
            canvas.drawPath(line, paint)
            canvas.translate(16f * side, -12f)
            canvas.rotate(180f)
        } else {
            val radians = Math.toRadians(junction.turn.toDouble())
            line.moveTo(0f, 40f)
            line.lineTo(0f, 0f)
            line.lineTo(30f * sin(radians).toFloat(), -30f * cos(radians).toFloat())
            paint.color = surfaceColor
            paint.strokeWidth = 13f
            canvas.drawPath(line, paint)
            paint.color = routeColor
            paint.strokeWidth = 8f
            canvas.drawPath(line, paint)
            canvas.rotate(junction.turn.toFloat())
        }
        line.rewind()
        line.moveTo(0f, -43f)
        line.lineTo(-12f, -23f)
        line.lineTo(12f, -23f)
        line.close()
        paint.style = Paint.Style.FILL
        paint.color = routeColor
        canvas.drawPath(line, paint)
    }
}
