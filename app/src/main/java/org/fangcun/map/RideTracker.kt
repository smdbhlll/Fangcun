package org.fangcun.map

/** Stop order comes from the selected journey. A polyline vertex is not necessarily a stop. */
class RideLine(val leg: Leg, val walkAfter: Leg? = null) {
    val exit get() = leg.exit ?: walkAfter?.exit
    val count = maxOf(leg.stopCount, leg.stops.size + 1)
    private val names = listOf(leg.from) + leg.stops + leg.to
    val points: List<Point?> = when {
        leg.stationPoints.all { it == null } -> emptyList()
        leg.stationPoints.size == count + 1 -> leg.stationPoints
        // Some providers report only boarding and alighting positions, with a total stop count.
        leg.stationPoints.size >= 2 && count in 1..1000 -> List(count + 1) { index ->
            when (index) {
                0 -> leg.stationPoints.first()
                count -> leg.stationPoints.last()
                else -> null
            }
        }
        else -> emptyList()
    }
    fun name(index: Int): String = when (index) {
        -1, 0 -> leg.from
        count -> leg.to
        else -> if (names.size == count + 1) names[index] else "第 $index 站"
    }
    fun nearest(position: Point): Int? {
        val radius = if (leg.mode == Mode.BUS) 65 else 120
        var closest: Int? = null
        var distance = radius + 1
        for ((index, point) in points.withIndex()) {
            val meters = point?.distanceTo(position) ?: continue
            if (meters < distance) {
                closest = index
                distance = meters
            }
        }
        return closest
    }
}

data class RideState(
    val line: RideLine,
    val next: RideLine?,
    val index: Int,
    val status: String,
    val remainingAfter: Int,
    val advanceStops: Int = 2,
    val closeToStop: Boolean = false
) {
    val station get() = line.name(index)
    val remaining get() = line.count - index.coerceAtLeast(0)
    val finished get() = remaining == 0 && next == null
    val reminder: String get() = when {
        index < 0 -> ""
        remaining == 0 -> "请下车"
        closeToStop -> "接近${line.leg.to}，请准备下车"
        remaining == 1 && advanceStops >= 1 -> "下一站${line.leg.to}，请准备下车"
        remaining == 2 && advanceStops == 2 -> "还有两站到${line.leg.to}，请留意下车"
        else -> ""
    }
    val connection: String get() = buildList {
        line.exit?.let { add("从${it.name}出站") }
        val walk = line.walkAfter
        if (walk != null && walk.minutes > 0) add("步行约${walk.minutes}分钟")
        if (next != null) {
            if (walk == null && line.leg.mode == Mode.METRO && next.leg.mode == Mode.METRO && line.leg.to == next.leg.from) {
                add("跟随站内换乘标识")
            }
            add("换乘${next.leg.boarding}")
        }
    }.joinToString("，")
    val message: String get() = when {
        index < 0 -> "请在${station}乘坐${line.leg.boarding}，到${line.leg.to}共${remaining}站"
        remaining == 0 -> listOf("已到${station}，请下车", connection).filter { it.isNotBlank() }.joinToString("，")
        reminder.isNotEmpty() -> reminder
        else -> "当前站${station}，距${line.leg.to}还有${remaining}站"
    }
}

class RideTracker(val journey: Journey, private val advanceStops: Int = 2, private val radius: Int = 0) {
    val lines = journey.legs.mapIndexedNotNull { i, leg ->
        if (leg.mode.transit) RideLine(leg, journey.legs.getOrNull(i + 1)?.takeIf { it.mode == Mode.WALK }) else null
    }
    private var closeToStop = false
    private var section = 0
    private var index = -1
    private var status = "等待定位"
    private var manualUntil = 0L
    private val line get() = lines[section]
    private val next get() = lines.getOrNull(section + 1)
    val state get() = RideState(line, next, index, status, lines.drop(section + 1).sumOf { it.count }, advanceStops, closeToStop)

    fun awaitBoarding() {
        if (index == line.count && next != null) section++
        index = -1
        closeToStop = false
        status = "等待定位"
        manualUntil = 0L
    }

    /** Underground, hold the last confirmed stop instead of advancing from a timetable. */
    fun update(point: Point?, accuracy: Float, now: Long) {
        if (now < manualUntil) return
        if (point == null || !accuracy.isFinite() || accuracy > 60f) {
            if (index < line.count) status = if (index < 0) "等待定位" else "上次确认"
            return
        }
        val found = line.nearest(point)
        if (found != null && found >= index) {
            if (found == line.count) closeToStop = false
            index = found
            status = if (index == line.count) "已到站" else "当前站"
        } else if (index == line.count) {
            // Shared transfer platforms do not prove boarding. Wait for the next distinct stop.
            val onward = next?.nearest(point) ?: return
            if (onward > 0) {
                section++
                closeToStop = false
                index = onward
                status = if (index == line.count) "已到站" else "当前站"
            }
        } else if (index >= 0) status = "上一站"
        if (radius > 0 && accuracy <= 40f && index >= 0 && index < line.count &&
            (line.count - index <= 2 || line.points.any { it == null })) {
            val target = line.points.lastOrNull() ?: return
            if (point.distanceTo(target) <= radius) closeToStop = true
        }
    }

    fun confirm(stop: Int, now: Long) {
        if (stop !in 0..line.count) return
        index = stop
        closeToStop = false
        manualUntil = now + 25000L
        status = if (index == line.count) "已到站" else "手动确认"
    }

    fun step(forward: Boolean, now: Long) {
        if (forward && index == line.count) {
            if (next == null) return
            section++
            index = 0
        } else if (!forward && index <= 0) {
            if (section == 0) return
            section--
            index = line.count
        } else index += if (forward) 1 else -1
        confirm(index, now)
    }
}
