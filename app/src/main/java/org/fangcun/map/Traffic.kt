package org.fangcun.map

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
