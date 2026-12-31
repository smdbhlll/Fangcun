package org.fangcun.map

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

enum class Flow(val label: String, val color: Int) {
    FREE("畅通", 0xff07976d.toInt()), SLOW("缓行", 0xffe69b16.toInt()),
    BUSY("拥堵", 0xffe04235.toInt()), BLOCKED("严重拥堵", 0xff922450.toInt())
}

/** Inclusive endpoints in the original road geometry, shared with turn and progress tracking. */
data class TrafficSpan(val start: Int, val end: Int, val flow: Flow, val meters: Int)
internal data class TrafficPiece(val status: String, val points: List<Point>)

private fun MutableList<TrafficSpan>.appendSpan(path: List<Point>, offset: Int, start: Int, end: Int, flow: Flow?) {
    if (flow == null || start < 0 || end !in start + 1..path.lastIndex) return
    val meters = (start until end).sumOf { path[it].distanceTo(path[it + 1]) }
    if (meters == 0) return
    val last = lastOrNull()
    if (last != null && last.end == offset + start && last.flow == flow) {
        this[lastIndex] = last.copy(end = offset + end, meters = last.meters + meters)
    } else add(TrafficSpan(offset + start, offset + end, flow, meters))
}

internal fun amapTraffic(path: List<Point>, offset: Int, pieces: List<TrafficPiece>) = buildList<TrafficSpan> {
    var cursor = 0
    for (piece in pieces) {
        if (piece.points.size < 2) continue
        val first = (cursor until path.size).firstOrNull { path[it] == piece.points.first() } ?: continue
        val end = (first + 1 until path.size).firstOrNull { path[it] == piece.points.last() } ?: continue
        val flow = Flow.entries.firstOrNull { it.label == piece.status }
        appendSpan(path, offset, first, end, flow)
        cursor = end
    }
}

internal fun baiduTraffic(path: List<Point>, offset: Int, conditions: List<JSONObject>) = buildList<TrafficSpan> {
    var start = 0
    for (part in conditions) {
        val count = part.optInt("geo_cnt")
        if (count !in 1..path.size - start) break
        val end = minOf(path.lastIndex, start + count)
        appendSpan(path, offset, start, end, Flow.entries.getOrNull(part.optInt("status") - 1))
        start = end
    }
}

internal fun tencentTraffic(path: List<Point>, speeds: List<JSONObject>) = buildList<TrafficSpan> {
    for (part in speeds) {
        val indices = part.optJSONArray("polyline_idx") ?: continue
        val from = indices.optInt(0, -1)
        val to = indices.optInt(1, -1)
        if (from < 0 || to < from || to / 2 >= path.size) continue
        val flow = when (part.optInt("level", -1)) {
            0 -> Flow.FREE
            1 -> Flow.SLOW
            2 -> Flow.BUSY
            4 -> Flow.BLOCKED
            else -> null
        }
        appendSpan(path, 0, from / 2, to / 2, flow)
    }
}

internal fun Ui.flowBadgeColors(flow: Flow): Pair<Int, Int> = when (flow) {
    Flow.FREE -> color(0xE3F5EF, 0x1D423A) to color(0x006F5F, 0x71E6C8)
    Flow.SLOW -> color(0xFFF3DB, 0x3D2E14) to color(0xB57200, 0xFFD27D)
    Flow.BUSY -> color(0xFDEAE8, 0x42211E) to color(0xC93529, 0xFF968C)
    Flow.BLOCKED -> color(0xF8E4EC, 0x3E1B2B) to color(0x881F4A, 0xF09BBF)
}

/** Integrated traffic-colored capsule progress bar with live position cursor. */
internal class TrafficProgressView(
    private val ui: Ui,
    private val spans: List<TrafficSpan>
) : View(ui) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val barRect = RectF()
    private val totalTrafficMeters = spans.sumOf { it.meters }.coerceAtLeast(1)
    var progressFraction = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val barH = ui.dp(6).toFloat()
        val top = (h - barH) / 2f
        val radius = barH / 2f
        barRect.set(0f, top, w, top + barH)
        clipPath.rewind()
        clipPath.addRoundRect(barRect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        paint.style = Paint.Style.FILL
        if (spans.isEmpty()) {
            paint.color = ui.color(0xDDE8E5, 0x26403D)
            canvas.drawRect(barRect, paint)
            paint.color = ui.accent
            canvas.drawRect(0f, top, w * progressFraction, top + barH, paint)
        } else {
            var x = 0f
            for (span in spans) {
                val segW = w * (span.meters.toFloat() / totalTrafficMeters)
                paint.color = span.flow.color
                canvas.drawRect(x, top, x + segW + 0.5f, top + barH, paint)
                x += segW
            }
            if (progressFraction > 0f) {
                paint.color = 0xFF9BA8AA.toInt()
                canvas.drawRect(0f, top, w * progressFraction, top + barH, paint)
            }
        }
        canvas.restore()
        val cursorR = ui.dp(5).toFloat()
        val cx = (w * progressFraction).coerceIn(cursorR + ui.dp(1), (w - cursorR - ui.dp(1)).coerceAtLeast(cursorR))
        val cy = h / 2f
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, cursorR + ui.dp(1).toFloat(), paint)
        paint.color = ui.jade
        canvas.drawCircle(cx, cy, cursorR - ui.dp(1).toFloat(), paint)
    }
}

internal fun Ui.trafficSummary(body: LinearLayout, leg: Leg) {
    if (leg.traffic.isEmpty()) return
    with(body) {
        gap(6)
        val total = leg.traffic.sumOf { it.meters }
        val bar = row()
        for (span in leg.traffic) {
            bar.add(android.view.View(context).apply { setBackgroundColor(span.flow.color) }, 0, dp(5), span.meters.toFloat() / total)
        }
        add(bar)
        gap(4)
        val text = Flow.entries.mapNotNull { flow ->
            val meters = leg.traffic.filter { it.flow == flow }.sumOf { it.meters }
            if (meters > 0) flow.label + distance(meters) else null
        }.joinToString(" · ")
        add(label(text, 13, secondary))
    }
}
