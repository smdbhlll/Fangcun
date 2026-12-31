package org.fangcun.map

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/** Project a strip of the approaching carriageway, with height in metres above the road. */
internal class LaneView(private val ui: Ui, guide: LaneGuide, private val route: List<Point>) : View(ui) {
    private val lanes = guide.lanes
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val centers = FloatArray(21)
    private val description = lanes.mapIndexed { index, lane ->
        "第${index + 1}车道 " + lane.arrows + if (lane.recommended) " 推荐" else ""
    }.joinToString("，")
    private var vehicle: Int? = null
    private var remaining = 0
    var status = ""
    private val span get() = minOf(width * 0.91f, ui.dp(124) * lanes.size.toFloat())

    init {
        background = ui.shape(0xff172c33.toInt(), 12)
        clipToOutline = true
        contentDescription = description
    }

    fun preview(segment: Int) = sample(segment, route[segment])

    fun update(state: RoadState) {
        remaining = state.remaining
        vehicle = state.estimatedLane
        contentDescription = description + (vehicle?.let { "，估算从左第${it}车道" } ?: "，所在车道未知")
        sample(state.segment, state.projected ?: route[state.segment])
    }

    // Sample the route every five metres. End the approach at abrupt turns and junctions.
    private fun sample(segment: Int, start: Point) {
        if (segment !in 0 until route.lastIndex) return
        val heading = route[segment].bearingTo(route[segment + 1])
        var previous = start
        var along = 0f
        var lateral = 0f
        var k = 1
        for (i in segment + 1..route.lastIndex) {
            val next = route[i]
            val length = previous.distanceTo(next).toFloat()
            if (length < 1) continue
            val delta = (previous.bearingTo(next) - heading + 540) % 360 - 180
            if (abs(delta) > 50) break
            val slope = sin(Math.toRadians(delta)).toFloat()
            while (k < centers.size && k * 5f <= along + length) {
                centers[k] = lateral + (k * 5f - along) * slope
                k++
            }
            if (k == centers.size) break
            lateral += length * slope
            along += length
            previous = next
        }
        while (k < centers.size) {
            centers[k] = centers[k - 1]
            k++
        }
        invalidate()
    }

    private fun scale(z: Float) = 24f / (24f + z)
    private fun y(z: Float, heightMeters: Float = 0f) = height * (scale(z) * (1.02f - heightMeters * 0.085f) - 0.02f)
    private fun x(lane: Float, z: Float): Float {
        val t = (z / 5).coerceIn(0f, centers.lastIndex.toFloat())
        val i = t.toInt().coerceAtMost(centers.lastIndex - 1)
        val shift = centers[i] + (centers[i + 1] - centers[i]) * (t - i)
        val offset = (shift / (3.5f * lanes.size)).coerceIn(-z * 0.014f, z * 0.014f)
        return width * 0.5f + span * (offset + lane / lanes.size - 0.5f) * scale(z)
    }

    private fun strip(canvas: Canvas, left: Float, right: Float, near: Float, far: Float, color: Int,
                      low: Float = 0f, high: Float = low) {
        path.rewind()
        path.moveTo(x(left, near), y(near, low))
        path.lineTo(x(left, far), y(far, low))
        path.lineTo(x(right, far), y(far, high))
        path.lineTo(x(right, near), y(near, high))
        path.close()
        paint.color = color
        canvas.drawPath(path, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val count = lanes.size.toFloat()
        paint.style = Paint.Style.FILL
        paint.color = if (vehicle != null) 0xff95d7ff.toInt() else 0xffbfd2da.toInt()
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = minOf(ui.dp(12).toFloat(), height * 0.115f)
        canvas.drawText(status, ui.dp(9).toFloat(), height * 0.145f, paint)
        paint.textAlign = Paint.Align.CENTER
        for (i in centers.lastIndex - 1 downTo 0) {
            val z = i * 5f
            val far = z + 5
            val roadColor = if (i % 2 == 0) 0xff384a55.toInt() else 0xff374954.toInt()
            strip(canvas, 0f, count, z, far, roadColor)
            for ((j, lane) in lanes.withIndex()) if (lane.recommended) {
                strip(canvas, j.toFloat(), j + 1f, z, far, 0xff008169.toInt())
            }
            for (side in 0..1) {
                val edge = side * count
                val outside = edge + if (side == 0) -0.09f else 0.09f
                strip(canvas, edge, outside, z, far, 0xff738891.toInt(), 0f, 0.95f)
                strip(canvas, outside, outside + 0.04f, z, far, 0xffdae6df.toInt(), 0.95f)
                strip(canvas, edge, edge + 0.025f, z, far, 0xfff3d889.toInt())
            }
        }
        val phase = (remaining % 10).toFloat()
        for (i in 1 until lanes.size) {
            for (dash in -1..9) {
                val z = dash * 10f + phase
                if (z + 5 > 0) strip(canvas, i - 0.016f, i + 0.016f, maxOf(z, 0f), z + 5, 0xccffffff.toInt())
            }
        }
        for ((i, lane) in lanes.withIndex()) {
            val center = i + 0.5f
            val selected = vehicle == i + 1
            paint.color = if (lane.recommended) Color.WHITE else 0xffe5eeee.toInt()
            paint.textSize = minOf(height * 0.15f, span * 0.42f / count)
            canvas.drawText((i + 1).toString(), x(center, 11f), y(11f), paint)
            val arrowScale = minOf(height / 175f, span * 0.48f / count / 44f)
            canvas.save()
            canvas.translate(x(center, 33f), y(33f))
            canvas.scale(arrowScale, arrowScale)
            paint.strokeWidth = if (lane.recommended) 4.2f else 3.4f
            paint.style = Paint.Style.STROKE
            for (symbol in lane.arrows) drawArrow(canvas, symbol)
            paint.style = Paint.Style.FILL
            canvas.restore()
            if (selected) drawCar(canvas, center)
        }
    }

    private fun drawCar(canvas: Canvas, lane: Float) {
        val left = lane - 0.27f
        val right = lane + 0.27f
        strip(canvas, left - 0.04f, right + 0.04f, 0.4f, 5.6f, 0x88071826.toInt())
        strip(canvas, left, right, 0.9f, 5.4f, 0xff267de8.toInt(), 0.55f)
        strip(canvas, left, left + 0.06f, 1.7f, 4.6f, 0xffa5dbff.toInt(), 0.55f, 1.35f)
        strip(canvas, right, right - 0.06f, 1.7f, 4.6f, 0xffa5dbff.toInt(), 0.55f, 1.35f)
        strip(canvas, left + 0.06f, right - 0.06f, 1.7f, 4.6f, 0xff53acff.toInt(), 1.35f)
        strip(canvas, left + 0.08f, right - 0.08f, 1.8f, 2.8f, 0xff183a63.toInt(), 1.36f)
        strip(canvas, left, left + 0.13f, 0.9f, 1.6f, 0xffff7462.toInt(), 0.6f)
        strip(canvas, right - 0.13f, right, 0.9f, 1.6f, 0xffff7462.toInt(), 0.6f)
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
