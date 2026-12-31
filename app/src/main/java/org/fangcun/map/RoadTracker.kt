package org.fangcun.map

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

enum class RoadPhase { WAITING, MOVING, OFF_ROUTE, ARRIVED }

data class Junction(val turn: Int, val branches: List<Int>)

data class RoadState(
    val phase: RoadPhase,
    val remaining: Int,
    val action: String,
    val instruction: String,
    val untilAction: Int = 0,
    val nextPoint: Point? = null,
    val segment: Int = 0,
    val projected: Point? = null,
    val mode: RouteMode = RouteMode.WALK,
    val guide: LaneGuide? = null,
    val untilGuide: Int = 0,
    val junction: Junction? = null,
    val exitRamp: Boolean = false,
    val followingAdvice: String = "",
    val roadLayout: LaneGuide? = null,
    val estimatedLane: Int? = null
) {
    val laneDiagram get() = guide ?: roadLayout
    val prompt get() = if (untilAction > 0) "${distance(untilAction)}后$action" else action
    val lanePrompt get() = guide?.let { "${distance(untilGuide)}后 · 建议${it.recommendation}" }
    private val announceGuide get() = guide != null && untilGuide <= (if (exitRamp) 500 else 250)
    val speech get() = buildString {
        if (guide == null || !announceGuide) {
            append(prompt)
            return@buildString
        }
        if (untilGuide == untilAction) append("$prompt，建议走${guide.recommendation}")
        else append("前方${distance(untilGuide)}，建议走${guide.recommendation}")
        if (untilGuide > 80 && followingAdvice.isNotEmpty()) append("。$followingAdvice")
        if (untilGuide != untilAction) append("。$prompt")
    }
    val announcement get() = when {
        phase != RoadPhase.MOVING -> phase.name
        mode.cycling && untilAction in 1..25 -> "$nextPoint:now"
        mode.cycling && untilAction in 26..100 -> "$nextPoint:soon"
        mode.cycling -> nextPoint.toString()
        mode == RouteMode.DRIVE -> {
            val range = when {
                untilAction <= 50 -> 50
                untilAction <= 200 -> 200
                untilAction <= 500 -> 500
                exitRamp && untilAction <= 1000 -> 1000
                else -> 0
            }
            val lane = guide?.index?.takeIf { announceGuide }
            "$nextPoint:$range:$lane:${lane != null && untilGuide <= 80}"
        }
        untilAction in 1..12 -> "$nextPoint:now"
        untilAction in 13..40 -> "$nextPoint:soon"
        else -> nextPoint.toString()
    }
}

/** Match fixes to segments, retaining along-route distance even on sparsely sampled roads. */
class RoadTracker(val leg: Leg, val target: String, val goal: Point = leg.path.last()) {
    val mode = leg.mode.routeMode
    internal var laneAtlas: LaneAtlas? = null
    private val position = LanePosition()
    private val destination = (if (mode.cycling) "骑行" else mode.label) + "至" + target
    private val path = leg.path
    private val scale = 111195.0
    private val longitudeScale = scale * cos(Math.toRadians(path.first().lat))
    private val x = DoubleArray(path.size) { (path[it].lon - path.first().lon) * longitudeScale }
    private val y = DoubleArray(path.size) { (path[it].lat - path.first().lat) * scale }
    private val cumulative = DoubleArray(path.size).apply {
        for (i in 1 until size) this[i] = this[i - 1] + hypot(x[i] - x[i - 1], y[i] - y[i - 1])
    }
    private val entranceGap = goal.distanceTo(path.last()).takeIf { it > 15 } ?: 0
    val length = (cumulative.last().roundToInt() + entranceGap).coerceAtLeast(1)
    private val steps = leg.steps.filter { it.start in 0 until path.lastIndex }.sortedBy { it.start }
    private val guides = if (mode == RouteMode.DRIVE)
        leg.laneGuides.filter { it.index in path.indices && it.lanes.size >= 2 && it.lanes.any(Lane::recommended) }
            .distinctBy { it.index }.sortedBy { it.index } else emptyList()
    private var lastAlong: Double? = null
    private var furthest = 0.0
    private var leavingStation = leg.exit != null && !leg.straightLine
    private var awaySince: Long? = null
    var state = RoadState(RoadPhase.WAITING, length, "正在定位", destination)
        private set
    val minutes get(): Int {
        val perMeter = when {
            leg.minutes > 0 -> leg.minutes.toDouble() / length
            mode == RouteMode.DRIVE -> 1.0 / 500
            mode == RouteMode.EBIKE -> 1.0 / 300
            mode == RouteMode.BIKE -> 1.0 / 225
            else -> 1.0 / 75
        }
        return ceil(state.remaining * perMeter).toInt()
    }

    private data class Match(val segment: Int, val along: Double, val gap: Double, val point: Point)

    private fun nearest(fix: Point, course: Float?): Match {
        val px = (fix.lon - path.first().lon) * longitudeScale
        val py = (fix.lat - path.first().lat) * scale
        val angle = course?.let { Math.toRadians(it.toDouble()) }
        val east = angle?.let(::sin) ?: 0.0
        val north = angle?.let(::cos) ?: 0.0
        var score = Double.POSITIVE_INFINITY
        var segment = 0
        var fraction = 0.0
        var bestAlong = 0.0
        var bestGap = hypot(px, py)
        for (i in 0 until path.lastIndex) {
            val dx = x[i + 1] - x[i]
            val dy = y[i + 1] - y[i]
            val squared = dx * dx + dy * dy
            if (squared < 0.0001) continue
            val t = (((px - x[i]) * dx + (py - y[i]) * dy) / squared).coerceIn(0.0, 1.0)
            val gap = hypot(px - x[i] - dx * t, py - y[i] - dy * t)
            val along = cumulative[i] + (cumulative[i + 1] - cumulative[i]) * t
            // Prefer continuity at crossings and on parallel sidewalks, but allow a fresh fix farther ahead.
            var penalty = lastAlong?.let { (abs(along - it) * 0.15).coerceAtMost(12.0) } ?: 0.0
            // Break ties at overlapping roads. Keep distance dominant outside a narrow corridor.
            if (angle != null && gap < score && squared >= 9) {
                val alignment = (east * dx + north * dy) / (cumulative[i + 1] - cumulative[i])
                penalty += 8.0 * (1.0 - alignment)
            }
            if (gap + penalty >= score) continue
            score = gap + penalty
            segment = i
            fraction = t
            bestAlong = along
            bestGap = gap
        }
        val a = path[segment]
        val b = path[segment + 1]
        val projected = Point(a.lat + (b.lat - a.lat) * fraction, a.lon + (b.lon - a.lon) * fraction)
        return Match(segment, bestAlong, bestGap, projected)
    }

    internal fun expireLane() {
        position.reset()
        if (state.estimatedLane != null) state = state.copy(estimatedLane = null)
    }

    fun update(point: Point?, accuracy: Float, now: Long, course: Float? = null) {
        if (state.phase == RoadPhase.ARRIVED) return
        if (point == null || accuracy > 40 || !accuracy.isFinite()) {
            awaySince = null
            position.reset()
            state = RoadState(RoadPhase.WAITING, state.remaining, "等待精确定位", destination)
            return
        }
        val direct = point.distanceTo(goal)
        val match = nearest(point, course?.takeIf { mode == RouteMode.DRIVE && it.isFinite() && accuracy <= 20 })
        val remaining = if (leg.straightLine) direct else (cumulative.last() - match.along).roundToInt()
        // A provider can snap a building or park entrance to a street away from the actual pin.
        val atPin = when {
            mode == RouteMode.DRIVE -> direct <= minOf(25, length / 3) && remaining <= 30
            mode.cycling -> direct <= minOf(18, length / 3) && remaining <= 22
            else -> direct <= minOf(15, length / 3) && (remaining <= 20 || entranceGap > 0)
        }
        if (accuracy <= 25 && atPin) {
            state = RoadState(RoadPhase.ARRIVED, 0, "已到达", target, segment = path.lastIndex - 1, projected = path.last())
            return
        }
        if (mode == RouteMode.WALK && (leg.straightLine || (remaining <= 18 && direct <= entranceGap + 25))) {
            awaySince = null
            val direction = point.directionTo(goal)
            val angle = point.bearingTo(goal).roundToInt() % 360
            val hint = if (leg.straightLine) "方位 $angle° · 前往$target" else "接近$target · 请留意实际入口"
            state = RoadState(RoadPhase.MOVING, direct, "向$direction，直线${distance(direct)}", hint)
            return
        }
        if (leavingStation) {
            val gate = leg.exit
            val gap = gate?.point?.distanceTo(point)
            if (gap != null && gap > 30 && match.gap > 30 && direct > 25) {
                state = RoadState(RoadPhase.MOVING, remaining + gap, "从${gate.name}出站", "距出口直线${distance(gap)}，请跟随站内标识")
                return
            }
            leavingStation = false
        }
        val access = leg.accessStart
        if (access != null && lastAlong == null && match.gap > 28) {
            val first = path.first()
            val gap = point.distanceTo(first)
            if (gap <= access.distanceTo(first) + 12) {
                awaySince = null
                state = RoadState(RoadPhase.MOVING, length + gap, "向${point.directionTo(first)}靠近步道",
                    "距步道起点直线${distance(gap)}，请留意实际入口")
                return
            }
        }
        val reverseDistance = if (mode.cycling) 40.0 else 65.0
        val reversing = mode.vehicle && furthest - match.along > maxOf(reverseDistance, accuracy * 2.5)
        if (match.gap > maxOf(28.0, accuracy * 1.5) || reversing) {
            position.reset()
            if (state.laneDiagram != null) state = state.copy(guide = null, untilGuide = 0, followingAdvice = "",
                roadLayout = null, estimatedLane = null)
            val since = awaySince ?: now
            awaySince = since
            if (now - since >= 3000) {
                val hint = if (reversing) "行驶方向与路线相反" else "距路线约${distance(match.gap.roundToInt())}"
                state = RoadState(RoadPhase.OFF_ROUTE, state.remaining, "已偏离路线", hint)
            }
            return
        }
        awaySince = null
        // Do not bounce back to the previous instruction from several metres of GNSS jitter.
        val previous = lastAlong
        val along = if (previous != null && previous - match.along in 0.0..8.0) previous else match.along
        lastAlong = along
        furthest = maxOf(furthest, along)
        val current = steps.indexOfLast { cumulative[it.start] <= along + 2.0 }
        val next = steps.getOrNull(current + 1)
        val end = next?.start ?: path.lastIndex
        val action = when {
            next != null -> {
                val turn = next.turn.ifBlank { turnAt(end) }
                val entering = mode.vehicle && next.road.isNotBlank() && next.road != steps.getOrNull(current)?.road
                val action = if (entering) "$turn，进入" + next.road else turn
                if (next.dismount) "$action，请下车推行" else action
            }
            mode.vehicle -> "到达目的地附近"
            entranceGap > 0 -> "抵达附近道路终点"
            else -> "到达$target"
        }
        val step = steps.getOrNull(current)
        // At a shared corner, projection may still select the incoming segment.
        val outgoing = maxOf(match.segment, step?.start ?: 0)
        val heading = path[outgoing].directionTo(path[outgoing + 1])
        val instruction = when {
            mode.vehicle -> {
                val road = step?.road?.ifBlank { null } ?: "当前道路"
                val verb = when {
                    step?.dismount == true -> "下车推行"
                    mode.cycling -> "骑行"
                    else -> "行驶"
                }
                "沿${road}向$heading$verb"
            }
            step == null -> "沿路线向${heading}走"
            step.road.isNotBlank() -> "沿${step.road}向${heading}走"
            step.instruction.isBlank() || "米" in step.instruction -> "向${heading}走"
            else -> step.instruction
        }
        val left = (cumulative.last() - along).roundToInt().coerceAtLeast(0) + entranceGap
        val until = (cumulative[end] - along).roundToInt().coerceAtLeast(0)
        val exitRamp = next?.exitRamp == true
        val lookAhead = if (exitRamp) 1000.0 else 500.0
        val guideIndex = if (accuracy <= 25 && match.gap <= 20) guides.indexOfFirst {
            it.index <= end && cumulative[it.index] - along in 2.0..lookAhead
        } else -1
        val guide = guides.getOrNull(guideIndex)
        val untilGuide = guide?.let { (cumulative[it.index] - along).roundToInt() } ?: 0
        val following = if (guide != null) followingAdvice(guideIndex, end) else ""
        val junction = if (mode == RouteMode.DRIVE && next != null && until <= 300 && end > 0) {
            junctionAt(end, next.branches, next.turn == "掉头")
        } else null
        val local = if (mode == RouteMode.DRIVE && accuracy <= 20 && match.gap <= 18) {
            laneAtlas?.match(match.point, path[match.segment].bearingTo(path[match.segment + 1]), point)
        } else null
        val consistent = local?.takeIf { (guide == null || guide.lanes.size == it.road.layout.lanes.size) &&
            until > 15 && (guide == null || untilGuide > 15) && abs(it.offset) <= 2.1 * it.road.layout.lanes.size }
        val lane = position.update(consistent, course, accuracy, now)
        state = RoadState(RoadPhase.MOVING, left, action, instruction, until, path[end], match.segment,
            match.point, mode, guide, untilGuide, junction, exitRamp, following, local?.road?.layout, lane)
    }

    private fun followingAdvice(index: Int, turn: Int): String {
        val current = guides[index]
        val following = guides.getOrNull(index + 1) ?: return ""
        // Preview a second decision only when there is no intervening turn.
        if (current.index < turn && following.index > turn) return ""
        if (current.index == turn && steps.any { it.start > turn && it.start < following.index }) return ""
        val gap = (cumulative[following.index] - cumulative[current.index]).roundToInt()
        if (gap !in 15..250) return ""
        return "再行${distance(gap)}，建议走${following.recommendation}"
    }

    private fun junctionAt(index: Int, branches: List<Int>, uTurn: Boolean = false): Junction {
        var before = index
        var after = index
        while (before > 0 && cumulative[index] - cumulative[before] < 7) before--
        while (after < path.lastIndex && cumulative[after] - cumulative[index] < 7) after++
        val incoming = atan2(x[index] - x[before], y[index] - y[before])
        val outgoing = atan2(x[after] - x[index], y[after] - y[index])
        val heading = Math.toDegrees(incoming).roundToInt()
        val delta = (Math.toDegrees(outgoing - incoming) + 540) % 360 - 180
        // A median crossover may start with a short perpendicular connector before reversing.
        val turn = if (uTurn) (if (delta > 0) 180 else -180) else delta.roundToInt()
        return Junction(turn, branches.map { (it - heading + 360) % 360 })
    }

    private fun turnAt(index: Int): String {
        val angle = junctionAt(index, emptyList()).turn
        return when {
            abs(angle) >= 155 -> "掉头"
            angle >= 50 -> "右转"
            angle <= -50 -> "左转"
            angle >= 22 -> "向右前方"
            angle <= -22 -> "向左前方"
            else -> "继续直行"
        }
    }
}
