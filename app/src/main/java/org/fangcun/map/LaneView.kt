package org.fangcun.map

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.ViewOutlineProvider

/** A schematic of the incoming lanes. Only route choices are highlighted. */
internal class LaneView(private val ui: Ui, guide: LaneGuide, private val onBanner: Boolean = false) : View(ui) {
    private val lanes = guide.lanes
    private val path = Path()
    private val clipPath = Path()
    private val clipRect = RectF()
    private val cornerRadius = ui.dp(12).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    var distanceLeft = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        background = if (onBanner) {
            ui.shape(0xFF143631.toInt(), 12, 0x24FFFFFF, 1f)
        } else {
            ui.shape(ui.color(0xe5efec, 0x162725), 12)
        }
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
        contentDescription = lanes.mapIndexed { index, lane ->
            "第${index + 1}车道 " + lane.arrows + if (lane.recommended) " 推荐" else ""
        }.joinToString("，")
    }

    // y goes from 0 (far end) to 1 (near edge).
    private fun edge(lane: Float, y: Float): Float {
        val span = minOf(width.toFloat(), ui.dp(112).toFloat() * lanes.size)
        return width * 0.5f + span * (lane / lanes.size - 0.5f) * (0.74f + 0.24f * y)
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        clipRect.set(0f, 0f, width.toFloat(), h)
        clipPath.rewind()
        clipPath.addRoundRect(clipRect, cornerRadius, cornerRadius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        paint.style = Paint.Style.FILL
        val recColor = if (onBanner) 0xff00896e.toInt() else 0xff00765e.toInt()
        val dimColor = if (onBanner) 0xff294348.toInt() else 0xff354c52.toInt()
        for ((i, lane) in lanes.withIndex()) {
            val left = i.toFloat()
            val right = left + 1f
            path.rewind()
            path.moveTo(edge(left, 0f), 0f)
            path.lineTo(edge(right, 0f), 0f)
            path.lineTo(edge(right, 1f), h)
            path.lineTo(edge(left, 1f), h)
            path.close()
            paint.color = if (lane.recommended) recColor else dimColor
            canvas.drawPath(path, paint)
        }
        // Move markings with route progress, including when updates are irregular.
        paint.color = 0x9cffffff.toInt()
        paint.strokeWidth = h * 0.017f
        val phase = (12 - distanceLeft % 12) / 12f
        for (i in 1 until lanes.size) {
            for (dash in -1..3) {
                val start = (dash + phase) / 4f
                val y1 = start.coerceAtLeast(0f)
                val y2 = (start + 0.13f).coerceAtMost(1f)
                if (y1 < y2) canvas.drawLine(edge(i.toFloat(), y1), h * y1, edge(i.toFloat(), y2), h * y2, paint)
            }
        }
        val span = minOf(width.toFloat(), ui.dp(112).toFloat() * lanes.size)
        val scale = minOf(h / 80f, span * 0.76f / lanes.size / 46f)
        for ((i, lane) in lanes.withIndex()) {
            paint.color = if (lane.recommended) Color.WHITE else 0xffc4d2d5.toInt()
            paint.textSize = minOf(h * 0.18f, span * 0.6f / lanes.size)
            canvas.drawText((i + 1).toString(), edge(i + 0.5f, 0.83f), h * 0.91f, paint)
            canvas.save()
            canvas.translate(edge(i + 0.5f, 0.38f), h * 0.38f)
            canvas.scale(scale, scale)
            paint.strokeWidth = if (lane.recommended) 3.8f else 3f
            paint.style = Paint.Style.STROKE
            for (symbol in lane.arrows) drawArrow(canvas, symbol)
            paint.style = Paint.Style.FILL
            canvas.restore()
        }
        canvas.restore()
    }

    private fun drawArrow(canvas: Canvas, symbol: Char) {
        if (symbol == '–') {
            canvas.drawLine(-6f, 0f, 6f, 0f, paint)
            return
        }
        canvas.save()
        if (symbol in "←↖↙") canvas.scale(-1f, 1f)
        path.rewind()
        path.moveTo(0f, 18f)
        val rotation = when (symbol) {
            '↑' -> 0f
            '↖', '↗' -> 45f
            '←', '→' -> 90f
            '↙', '↘' -> 135f
            else -> 180f
        }
        if (symbol == '↶') {
            path.lineTo(0f, -8f)
            path.cubicTo(0f, -20f, -14f, -20f, -14f, -8f)
            canvas.drawPath(path, paint)
            canvas.translate(-14f, -8f)
        } else {
            path.lineTo(0f, -2f)
            canvas.drawPath(path, paint)
            canvas.translate(0f, -2f)
        }
        canvas.rotate(rotation)
        path.rewind()
        path.moveTo(0f, 0f)
        path.lineTo(0f, -17f)
        path.moveTo(-6f, -11f)
        path.lineTo(0f, -17f)
        path.lineTo(6f, -11f)
        canvas.drawPath(path, paint)
        canvas.restore()
    }
}
