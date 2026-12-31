package org.fangcun.map

import kotlin.math.*

/** WGS84 in decimal degrees. */
data class Point(val lat: Double, val lon: Double) {
    fun bearingTo(other: Point): Double {
        val delta = Math.toRadians(other.lon - lon)
        val a = Math.toRadians(lat)
        val b = Math.toRadians(other.lat)
        val radians = atan2(sin(delta) * cos(b), cos(a) * sin(b) - sin(a) * cos(b) * cos(delta))
        return (Math.toDegrees(radians) + 360) % 360
    }

    fun directionTo(other: Point): String {
        val compass = listOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")
        return compass[(bearingTo(other) / 45).roundToInt() % 8]
    }

    fun distanceTo(other: Point): Int {
        val dLat = Math.toRadians(other.lat - lat)
        val dLon = Math.toRadians(other.lon - lon)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat)) *
            cos(Math.toRadians(other.lat)) * sin(dLon / 2).pow(2)
        return (12_742_000 * asin(sqrt(a.coerceIn(0.0, 1.0)))).roundToInt()
    }
}

private val defaultMarker = Marker()

data class Place(
    val name: String,
    val point: Point,
    val city: String = "",
    val detail: String = "",
    val region: Region = Region(),
    val isCurrentLocation: Boolean = false,
    val marker: Marker = defaultMarker
)

fun Point.myLocation(city: String = "") = Place("我的位置", this, city, isCurrentLocation = true)

enum class WalkSource(val label: String) { ONLINE("在线道路"), LOCAL("离线道路"), DIRECT("直线指引") }

internal fun directWalk(start: Place, end: Place): Journey {
    val meters = start.point.distanceTo(end.point)
    val leg = Leg(Mode.WALK, "直线指引", start.name, end.name, meters = meters,
        path = listOf(start.point, end.point), straightLine = true)
    return Journey(listOf(leg), 0, "直线指引", walkSource = WalkSource.DIRECT,
        note = "显示目标方位和直线距离。请根据现场道路选择可通行的路径。")
}

enum class RouteMode(val label: String) {
    TRANSIT("公交 · 地铁"), WALK("步行"), BIKE("自行车"), EBIKE("电动车"), DRIVE("驾车");

    val cycling get() = this == BIKE || this == EBIKE
    val vehicle get() = cycling || this == DRIVE
    val roadMode get() = Mode.entries.single { it.routeMode == this }
    val preferences get() = if (this == DRIVE) {
        listOf(RoutePreference.DEFAULT, RoutePreference.FAST, RoutePreference.SHORT, RoutePreference.AVOID)
    } else if (this == TRANSIT) {
        listOf(RoutePreference.DEFAULT, RoutePreference.FAST, RoutePreference.LESS_WALK, RoutePreference.FEWER_TRANSFERS)
    } else listOf(RoutePreference.DEFAULT, RoutePreference.FAST, RoutePreference.SHORT)
}

enum class Mode(val routeMode: RouteMode = RouteMode.TRANSIT) {
    WALK(RouteMode.WALK), METRO, BUS, RAIL, DRIVE(RouteMode.DRIVE), BIKE(RouteMode.BIKE), EBIKE(RouteMode.EBIKE);
    val transit get() = routeMode == RouteMode.TRANSIT
}

enum class RoutePreference(val label: String) {
    DEFAULT("推荐"), FAST("时间短"), SHORT("距离短"), LESS_WALK("少步行"), FEWER_TRANSFERS("少换乘"), AVOID("避拥堵");

    // Stable ordering preserves the provider's recommendation for equivalent routes.
    fun rank(plans: List<Journey>): List<Journey> = when (this) {
        DEFAULT, AVOID -> plans
        FAST -> plans.sortedBy { plan -> plan.durationSeconds.takeIf { it > 0 } ?: Int.MAX_VALUE }
        SHORT -> plans.sortedBy { plan -> plan.legs.sumOf { it.meters }.takeIf { it > 0 } ?: Int.MAX_VALUE }
        LESS_WALK -> plans.sortedBy { it.walkingMeters }
        FEWER_TRANSFERS -> plans.sortedBy { it.transfers }
    }
}

/** Lanes are in road order, left to right. Only the routing service selects valid lanes. */
data class Lane(val arrows: String, val recommended: Boolean)
data class LaneGuide(val index: Int, val lanes: List<Lane>) {
    val recommendation get() = "从左数第" + lanes.indices.filter { lanes[it].recommended }
        .joinToString("、") { (it + 1).toString() } + "车道"
}

/** Index of the first point on this instruction's section of the road. */
data class RoadStep(val start: Int, val instruction: String, val turn: String = "", val road: String = "",
                    val dismount: Boolean = false, val branches: List<Int> = emptyList(),
                    val exitRamp: Boolean = false)

data class Gate(val name: String, val point: Point?)

data class Leg(
    val mode: Mode,
    val title: String,
    val from: String = "",
    val to: String = "",
    val direction: String = "",
    val stops: List<String> = emptyList(), // intermediate stops only
    val stopCount: Int = 0, // including destination
    val meters: Int = 0,
    val minutes: Int = 0,
    val path: List<Point> = emptyList(),
    val instructions: List<String> = emptyList(),
    val color: Int = 0, // optional ARGB
    // Online polylines describe roads, whereas only stop coordinates identify a station.
    val stationPoints: List<Point?> = emptyList(),
    val steps: List<RoadStep> = emptyList(),
    val straightLine: Boolean = false,
    val laneGuides: List<LaneGuide> = emptyList(),
    val entrance: Gate? = null,
    val exit: Gate? = null,
    val traffic: List<TrafficSpan> = emptyList(),
    // Exact walk endpoints before snapping to a local road.
    val accessStart: Point? = null,
    val accessEnd: Point? = null
) {
    val boarding get() = title + if (direction.isBlank()) "" else " · 开往$direction"
    val gateHint get() = listOfNotNull(exit?.let { "从${it.name}出站" }, entrance?.let { "从${it.name}进站" }).joinToString(" · ")
}

data class Journey(
    val legs: List<Leg>,
    val minutes: Int,
    val source: String,
    val fare: String = "",
    val note: String = "",
    val durationSeconds: Int = minutes * 60,
    val walkSource: WalkSource = WalkSource.ONLINE,
    val avoidSteps: Boolean = false
) {
    val mode get() = legs.singleOrNull()?.mode?.routeMode ?: RouteMode.TRANSIT
    val driving get() = mode == RouteMode.DRIVE
    val walkingMeters get() = legs.filter { it.mode == Mode.WALK }.sumOf { it.meters }
    val transfers get() = (legs.count { it.mode.transit } - 1).coerceAtLeast(0)
}
