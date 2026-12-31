package org.fangcun.map

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

internal fun CityGraph.route(start: Place, end: Place, mode: RouteMode, preference: RoutePreference,
                            avoidSteps: Boolean): Journey {
    val router = CityRouter(this, mode, preference, mode == RouteMode.WALK && avoidSteps,
        (start.point.lat + end.point.lat) / 2)
    return router.route(start, end)
}

private class CityRouter(
    val graph: CityGraph, val mode: RouteMode, val preference: RoutePreference, val avoidSteps: Boolean,
    latitude: Double
) {
    private val maxSpeed = when (mode) {
        RouteMode.DRIVE -> 120.0
        RouteMode.BIKE -> 25.0
        RouteMode.WALK -> 5.0
        else -> throw IllegalArgumentException("城市离线地图不支持该出行方式")
    }
    private val north = 111195.0
    private val east = north * cos(Math.toRadians(latitude))
    private fun meters(a: Point, b: Point) = hypot((a.lon - b.lon) * east, (a.lat - b.lat) * north)

    private fun speed(edge: Int) = if (avoidSteps && graph.stairs(edge)) 0 else graph.speed(edge, mode)

    private class Snap(val point: Point, val edge: Int, val fraction: Double, val node: Int) {
        fun along(direction: Int) = if (edge == direction) fraction else 1 - fraction
    }

    private fun snap(place: Place, depart: Boolean, probe: Double): Snap {
        val p = place.point
        val radius = when (mode) {
            RouteMode.DRIVE -> 150
            RouteMode.BIKE -> 100
            else -> 75
        }
        // The pack splits long roads every 200 m. Include both ends of a nearby segment.
        val lat = (radius + 210) / north
        val lon = (radius + 210) / east
        val candidates = mutableListOf<Snap>()
        graph.nodes(p.lat - lat, p.lon - lon, p.lat + lat, p.lon + lon) { node ->
            val a = graph.point(node)
            val x = (p.lon - a.lon) * east
            val y = (p.lat - a.lat) * north
            for (edge in graph.first(node) until graph.limit(node)) {
                val other = graph.reverse(edge)
                if (edge > other || speed(edge) == 0 && speed(other) == 0) continue
                val end = graph.end(edge)
                val b = graph.point(end)
                val dx = (b.lon - a.lon) * east
                val dy = (b.lat - a.lat) * north
                val squared = dx * dx + dy * dy
                if (squared == 0.0) continue
                val fraction = ((x * dx + y * dy) / squared).coerceIn(0.0, 1.0)
                val gap = hypot(x - dx * fraction, y - dy * fraction)
                if (gap > radius) continue
                val snap = when (fraction) {
                    0.0 -> Snap(a, edge, fraction, node)
                    1.0 -> Snap(b, edge, fraction, end)
                    else -> Snap(Point(a.lat + (b.lat - a.lat) * fraction, a.lon + (b.lon - a.lon) * fraction),
                        edge, fraction, -1)
                }
                candidates.add(snap)
            }
        }
        candidates.sortBy { meters(p, it.point) }
        val isolated = HashSet<Int>()
        val closest = candidates.firstOrNull { probe == 0.0 || hasAccess(it, depart, probe, isolated) }
        return requireNotNull(closest) { "${place.name}附近 $radius 米内没有连通的${mode.label}道路，请靠近道路选点" }
    }

    // For long trips, reject a snap only if its accessible component is confined to a small
    // neighbourhood. Search backwards at the destination: a road might only allow departures.
    private fun hasAccess(snap: Snap, depart: Boolean, probe: Double, isolated: MutableSet<Int>): Boolean {
        val seen = HashSet<Int>()
        val pending = ArrayDeque<Int>()
        fun visit(edge: Int, incoming: Int = -1) {
            if (edge in isolated || edge in seen) return
            val actual = if (depart) edge else graph.reverse(edge)
            if (speed(actual) == 0) return
            if (incoming >= 0) {
                if (edge == graph.reverse(incoming)) return
                val allowed = if (depart) graph.allowed(incoming, actual, mode)
                    else graph.allowed(actual, graph.reverse(incoming), mode)
                if (!allowed) return
            }
            seen.add(edge)
            pending.add(edge)
        }
        if (snap.node < 0) {
            visit(snap.edge)
            visit(graph.reverse(snap.edge))
        } else {
            for (edge in graph.first(snap.node) until graph.limit(snap.node)) visit(edge)
        }
        while (pending.isNotEmpty()) {
            val edge = pending.removeLast()
            val node = graph.end(edge)
            if (seen.size >= 1024 || meters(snap.point, graph.point(node)) >= probe) return true
            for (next in graph.first(node) until graph.limit(node)) visit(next, edge)
        }
        isolated.addAll(seen)
        return false
    }

    // Express all costs in equivalent metres. Even the fastest edge costs at least its length,
    // so straight-line distance is a lower bound for all three preferences.
    private fun weight(edge: Int, speed: Int): Double = when (preference) {
        RoutePreference.SHORT -> 1.0
        RoutePreference.FAST -> maxSpeed / speed
        else -> {
            val mixed = 0.7 * maxSpeed / speed + 0.3
            if (mode == RouteMode.BIKE && graph.rank(edge) <= 2) mixed * 1.25 else mixed
        }
    }

    private class Visit(val edge: Int, val cost: Float, val estimate: Float)

    // Only allocate pages for visited parts of the city. Store two primitives per directed edge.
    private class Page {
        val costs = FloatArray(SIZE) { Float.POSITIVE_INFINITY }
        val previous = IntArray(SIZE)
        companion object { const val SIZE = 1024 }
    }

    /** A* keeps distinct arrivals at a junction because a banned turn depends on the incoming road. */
    private fun search(from: Snap, to: Snap): List<Int> {
        val pages = arrayOfNulls<Page>((graph.edgeCount + Page.SIZE - 1) / Page.SIZE)
        fun page(edge: Int): Page {
            val index = edge / Page.SIZE
            return pages[index] ?: Page().also { pages[index] = it }
        }
        val queue = PriorityQueue<Visit> { a, b -> a.estimate.compareTo(b.estimate) }
        var best = Float.POSITIVE_INFINITY
        var last = -1
        var partial = -1
        val reverseGoal = graph.reverse(to.edge)

        fun follow(previous: Visit, start: Point, edge: Int) {
            val speed = speed(edge)
            if (speed == 0) return
            if (previous.edge >= 0 && (edge == graph.reverse(previous.edge) ||
                    !graph.allowed(previous.edge, edge, mode))) return
            val factor = weight(edge, speed)
            // A projected finish can be reached without traversing the rest of its edge.
            // On the first edge the finish must be ahead in the permitted direction.
            if (to.node < 0 && (edge == to.edge || edge == reverseGoal) &&
                (previous.edge >= 0 || from.node >= 0 || from.along(edge) < to.along(edge))) {
                val total = (previous.cost + meters(start, to.point) * factor).toFloat()
                if (total < best) {
                    best = total
                    last = previous.edge
                    partial = edge
                }
                return
            }
            val end = graph.end(edge)
            val point = graph.point(end)
            val cost = (previous.cost + meters(start, point) * factor).toFloat()
            val record = page(edge)
            val index = edge % Page.SIZE
            if (cost >= record.costs[index]) return
            val estimate = (cost + meters(point, to.point)).toFloat()
            if (estimate >= best) return
            record.costs[index] = cost
            record.previous[index] = previous.edge
            if (end == to.node) {
                best = cost
                last = edge
                partial = -1
            } else queue.add(Visit(edge, cost, estimate))
        }

        val origin = Visit(-1, 0f, 0f)
        if (from.node < 0) {
            follow(origin, from.point, from.edge)
            follow(origin, from.point, graph.reverse(from.edge))
        } else queue.add(origin)
        var visits = 0
        while (queue.isNotEmpty()) {
            if (visits++ % 1024 == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
            val visit = queue.remove()
            if (visit.estimate >= best) break
            val incoming = visit.edge
            if (incoming >= 0 && visit.cost > page(incoming).costs[incoming % Page.SIZE]) continue
            val node = if (incoming < 0) from.node else graph.end(incoming)
            val start = graph.point(node)
            for (edge in graph.first(node) until graph.limit(node)) follow(visit, start, edge)
        }
        require(best.isFinite()) { "离线地图中没有连通的${mode.label}路线，请调整选点" }
        val route = mutableListOf<Int>()
        if (partial >= 0) route.add(partial)
        while (last >= 0) {
            route.add(last)
            last = page(last).previous[last % Page.SIZE]
        }
        route.reverse()
        return route
    }

    fun route(start: Place, end: Place): Journey {
        // Leave room for two 150 m projections and a final partial segment of up to 200 m.
        val span = meters(start.point, end.point)
        val probe = if (span > 1000) minOf(span - 500, 1500.0) else 0.0
        val from = snap(start, depart = true, probe)
        val to = snap(end, depart = false, probe)
        require(meters(from.point, to.point) >= 2) { "起终点匹配到同一道路位置，请重新选点" }
        val edges = search(from, to)
        val path = buildList {
            add(from.point)
            for (i in 0 until edges.lastIndex) add(graph.point(graph.end(edges[i])))
            add(to.point)
        }
        val walk = mode == RouteMode.WALK
        val gap = if (walk) start.point.distanceTo(from.point) + end.point.distanceTo(to.point) else 0
        val cumulative = DoubleArray(path.size)
        var seconds = gap / 1.25
        for ((index, edge) in edges.withIndex()) {
            val length = meters(path[index], path[index + 1])
            cumulative[index + 1] = cumulative[index] + length
            val metersPerSecond = speed(edge) / 3.6
            seconds += length / (if (walk) minOf(1.25, metersPerSecond) else metersPerSecond)
        }
        val duration = seconds.roundToInt().coerceAtLeast(1)
        val steps = directions(path, edges, cumulative)
        val leg = Leg(mode.roadMode, "离线${mode.label}", start.name, end.name, path = path,
            meters = cumulative.last().roundToInt() + gap, minutes = (duration + 59) / 60,
            steps = steps, instructions = steps.map { it.instruction },
            accessStart = if (walk) start.point else null, accessEnd = if (walk) end.point else null)
        return Journey(listOf(leg), leg.minutes, "${graph.name} · ${leg.title}", durationSeconds = duration,
            walkSource = WalkSource.LOCAL, avoidSteps = avoidSteps,
            note = "起终点按附近道路匹配，用时按离线路网估算。限行、封路和通行方向请以现场标志为准。")
    }

    private fun directions(path: List<Point>, edges: List<Int>, cumulative: DoubleArray): List<RoadStep> {
        val steps = mutableListOf<RoadStep>()
        for ((index, edge) in edges.withIndex()) {
            val p = path[index]
            val road = if (graph.stairs(edge)) "楼梯" else graph.roadName(edge)
            val bearing = p.bearingTo(path[index + 1])
            val delta = if (index == 0) 0.0 else (bearing - path[index - 1].bearingTo(p) + 540) % 360 - 180
            if (index > 0 && road == steps.last().road && abs(delta) < 40) continue
            val turn = when {
                index == 0 -> "向${p.directionTo(path[1])}出发"
                abs(delta) >= 155 -> "掉头"
                delta >= 50 -> "右转"
                delta <= -50 -> "左转"
                delta >= 22 -> "向右前方"
                delta <= -22 -> "向左前方"
                else -> "直行"
            }
            val branches = if (mode == RouteMode.DRIVE && index > 0) {
                val node = graph.end(edges[index - 1])
                (graph.first(node) until graph.limit(node)).filter {
                    speed(it) > 0 || speed(graph.reverse(it)) > 0
                }.map { p.bearingTo(graph.point(graph.end(it))).roundToInt() % 360 }.distinct()
            } else emptyList()
            steps.add(RoadStep(index, "", turn, road, branches = branches))
        }
        val verb = when (mode) {
            RouteMode.DRIVE -> "行驶"
            RouteMode.BIKE -> "骑行"
            else -> "步行"
        }
        return steps.mapIndexed { index, step ->
            val until = steps.getOrNull(index + 1)?.start ?: path.lastIndex
            val length = distance((cumulative[until] - cumulative[step.start]).roundToInt())
            val along = if (step.road.isBlank()) "" else "沿${step.road}"
            step.copy(instruction = "${step.turn}，$along$verb $length")
        }
    }
}
