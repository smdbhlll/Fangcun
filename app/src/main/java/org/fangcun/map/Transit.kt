package org.fangcun.map

import android.content.Context
import java.io.BufferedReader
import kotlin.math.abs

/** A read-only, timetable-free index. Coordinates and station sequences are from OSM. */
class Transit internal constructor(reader: BufferedReader, val regions: Regions? = null) {
    constructor(context: Context) : this(context.assets.open("transit/network.tsv").bufferedReader(),
        Regions(context.assets.open("transit/regions.bin")))

    private val networks = mutableListOf<Network>()
    private val landmarks = mutableListOf<Place>()
    private val gates = mutableMapOf<Point, MutableList<Gate>>()
    fun gatesAt(station: Point): List<Gate> = gates[station].orEmpty()
    private val shapes = mutableListOf<Leg>()

    init {
        reader.useLines { rows ->
            for (row in rows) {
                val data = row.split('\t')
                val type = data[0]
                val name = data[1]
                fun point() = Point(data[2].toInt() / 100000.0, data[3].toInt() / 100000.0)
                if (type == "C") {
                    networks.add(Network(Place(name, point(), name)))
                    continue
                }
                val city = networks.last()
                when (type) {
                    "E" -> {
                        val station = city.stops[data[4].toInt()]
                        gates.getOrPut(station.point) { mutableListOf() }.add(Gate(name + "口", point()))
                    }
                    "P" -> landmarks.add(Place(name, point(), city.center.name, "地标"))
                    "M", "B" -> {
                        val kind = if (type == "M") "地铁" else "公交"
                        city.stops.add(Place(name, point(), city.center.name, "$kind · " + data[4]))
                        city.walks.add(numbers(data.getOrNull(5).orEmpty()))
                    }
                    "L", "R", "G" -> {
                        val ids = numbers(data[4])
                        val color = data[2].toInt(16) or 0xff000000.toInt()
                        val mode = if (type == "G") Mode.BUS else Mode.METRO
                        val service = Service(mode, name, color, data[3], ids, city.stops)
                        city.services.add(service)
                        if (type == "L") {
                            shapes.add(Leg(mode, name, path = ids.map { city.stops[it].point }, color = color))
                        }
                    }
                }
            }
        }
    }

    val stations: List<Place> = networks.flatMap { it.stops }
    val lines: List<Leg> get() = shapes
    val cities: List<Place> = networks.map { it.center }

    fun search(query: String, center: Point, limit: Int = 20, favorites: List<Place> = emptyList()): List<Place> {
        if (limit <= 0) return emptyList()
        val q = query.trim().replace(" ", "")
        if (q.isEmpty()) {
            val closest = stations.map { it to center.distanceTo(it.point) }.sortedBy { it.second }
                .map { it.first }.distinctBy { Triple(it.city, it.name, it.detail.take(2)) }.take(limit)
            return rankPlaces(closest, center, regions, nearby = true)
        }
        val matches = mutableListOf<Place>()
        matches.addAll(cities.filter { it.name == q.removeSuffix("市") })
        val lines = mutableListOf<Place>()
        val stationName = q.removePrefix("地铁").removeSuffix("站")
        val lineName = q.removePrefix("地铁").removePrefix("公交")
        val candidates = favorites.asSequence() + stations + landmarks
        for (p in candidates) {
            when {
                stationName == p.name || p.name.contains(q, true) -> matches.add(p)
                q.startsWith(p.city) && q.removePrefix(p.city).removePrefix("市") == p.name -> matches.add(p)
                lineName.isNotEmpty() && p.detail.contains(lineName, true) && p.detail != "地标" -> {
                    val index = p.detail.indexOf(lineName, ignoreCase = true)
                    if (index > 0 && p.detail[index - 1].isDigit() && lineName.first().isDigit()) continue
                    lines.add(p)
                }
                else -> continue
            }
        }
        val places = rankPlaces(matches, center, regions) + rankPlaces(lines, center, regions)
        return places.asSequence().distinctBy { it.point }
            .distinctBy { listOf(it.region.city, it.region.district, it.name, it.detail.take(2)) }
            .take(limit).toList()
    }

    fun routes(start: Place, end: Place, preference: RoutePreference = RoutePreference.DEFAULT): List<Journey> {
        if (start.point.distanceTo(end.point) < 80) return emptyList()
        val plans = mutableListOf<Journey>()
        for (network in networks) {
            if (start.point.distanceTo(network.center.point) > 180000) continue
            val access = network.near(start.point)
            if (access.isEmpty()) continue
            val exit = network.near(end.point)
            if (exit.isEmpty()) continue
            val from = network.solve(access, exit, walkWeight = 1)
            val lessWalking = network.solve(access, exit, walkWeight = 3)
            for (ride in from + lessWalking) plans.add(network.journey(ride, start, end, gates))
        }
        val sorted = plans.sortedBy { it.minutes + 3 * it.transfers + it.walkingMeters / 350 }
        val ranked = preference.rank(sorted)
        val best = ranked.firstOrNull() ?: return emptyList()
        return ranked.filter { it.minutes <= best.minutes * 1.6 + 7 }
            .distinctBy { plan -> plan.legs.filter { it.mode != Mode.WALK }.map { it.title } }
            .take(3)
    }

}

private const val UNREACHED = 1_000_000

private fun numbers(value: String): IntArray {
    if (value.isEmpty()) return intArrayOf()
    val result = IntArray(1 + value.count { it == ',' })
    var index = 0
    for (c in value) {
        if (c == ',') index++ else result[index] = result[index] * 10 + (c - '0')
    }
    return result
}

private fun walkingSeconds(meters: Int) = meters * 4 / 5

private class Service(
    val mode: Mode,
    val name: String,
    val color: Int,
    val loop: String,
    ids: IntArray,
    stops: List<Place>
) {
    // Extend a loop through its nominal terminus so riders can stay on the train.
    val route = if (loop.isEmpty()) ids else ids + ids.copyOfRange(1, ids.lastIndex)
    val elapsed = IntArray(route.size)
    val waitSeconds = if (mode == Mode.BUS) 360 else 180

    init {
        for (i in 1..route.lastIndex) {
            val d = stops[route[i - 1]].point.distanceTo(stops[route[i]].point)
            val seconds = if (mode == Mode.BUS) d / 6 + 30 else d / 13 + 45
            elapsed[i] = elapsed[i - 1] + seconds
        }
    }
}

private class Ride(val previous: Ride?, val service: Service, val board: Int, val alight: Int)

private class Network(val center: Place) {
    val stops = mutableListOf<Place>()
    val walks = mutableListOf<IntArray>()
    val services = mutableListOf<Service>()

    fun near(point: Point): List<Pair<Int, Int>> = buildList {
        for (i in stops.indices) {
            val p = stops[i].point
            if (abs(point.lat - p.lat) > 0.014 || abs(point.lon - p.lon) > 0.025) continue
            val meters = p.distanceTo(point)
            if (meters <= 1400) add(i to meters)
        }
    }

    /** Scan each directional service once per boarding. A round can only board
     *  from the preceding round, preventing zero-time chains of transfers. */
    fun solve(access: List<Pair<Int, Int>>, exit: List<Pair<Int, Int>>, walkWeight: Int): List<Ride> {
        val costs = IntArray(stops.size) { UNREACHED }
        val paths = arrayOfNulls<Ride>(stops.size)
        for ((i, d) in access) costs[i] = walkingSeconds(d) * walkWeight
        var best = UNREACHED
        val results = mutableListOf<Ride>()
        repeat(7) { round ->
            val arrival = IntArray(stops.size) { UNREACHED }
            val rides = arrayOfNulls<Ride>(stops.size)
            for (service in services) {
                var boarded = -1
                var departure = UNREACHED
                for (index in service.route.indices) {
                    val stop = service.route[index]
                    val seconds = service.elapsed[index]
                    val cost = departure + seconds
                    if (cost < arrival[stop] && cost < costs[stop]) {
                        arrival[stop] = cost
                        rides[stop] = Ride(paths[service.route[boarded]], service, boarded, index)
                    }
                    val next = costs[stop] + service.waitSeconds + (if (round == 0) 0 else 120)
                    if (next < cost && next < best) {
                        departure = next - seconds
                        boarded = index
                    }
                }
            }
            var finish: Ride? = null
            for ((i, d) in exit) {
                val total = arrival[i] + walkingSeconds(d) * walkWeight
                if (total < best) {
                    best = total
                    finish = rides[i]
                }
            }
            if (finish != null) results.add(finish)

            var improved = false
            for (i in stops.indices) {
                val ride = rides[i] ?: continue
                if (arrival[i] >= best) continue
                if (arrival[i] < costs[i]) {
                    costs[i] = arrival[i]
                    paths[i] = ride
                    improved = true
                }
                val links = walks[i]
                for (j in links.indices step 2) {
                    val target = links[j]
                    val cost = arrival[i] + walkingSeconds(links[j + 1]) * walkWeight
                    if (cost < costs[target]) {
                        costs[target] = cost
                        paths[target] = ride
                        improved = true
                    }
                }
            }
            if (!improved) return results
        }
        return results
    }

    fun journey(last: Ride, start: Place, end: Place, gates: Map<Point, List<Gate>>): Journey {
        val legs = mutableListOf<Leg>()
        var previous = start
        var waiting = 0
        fun walkTo(next: Place, boarding: Boolean) {
            // A GPS fix rounded to device precision can differ from the same stop by centimetres.
            val direct = previous.point.distanceTo(next.point)
            if (direct == 0 || direct <= 15 && (legs.isEmpty() || !boarding)) return
            val exit = if (legs.isEmpty()) null else gates[previous.point]?.minByOrNull { it.point!!.distanceTo(next.point) }
            val startPoint = exit?.point ?: previous.point
            val entry = if (!boarding) null else gates[next.point]?.minByOrNull { it.point!!.distanceTo(startPoint) }
            val path = listOfNotNull(previous.point, exit?.point, entry?.point, next.point)
            val meters = path.zipWithNext().sumOf { (a, b) -> a.distanceTo(b) }
            val instructions = listOfNotNull(exit?.let { "建议从${it.name}出站" }, entry?.let { "建议从${it.name}进站" })
            legs.add(Leg(Mode.WALK, "步行至" + next.name, previous.name, next.name,
                meters = meters, minutes = (walkingSeconds(meters) + 59) / 60, instructions = instructions,
                path = path, straightLine = true, exit = exit, entrance = entry))
        }
        for (ride in generateSequence(last) { it.previous }.toList().asReversed()) {
            val line = ride.service
            val section = (ride.board..ride.alight).map { stops[line.route[it]] }
            walkTo(section.first(), true)
            val direction = if (line.loop.isEmpty()) stops[line.route.last()].name
                else line.loop + " · 下一站" + section[1].name
            val elapsed = line.elapsed[ride.alight] - line.elapsed[ride.board]
            val meters = section.zipWithNext().sumOf { (a, b) -> a.point.distanceTo(b.point) }
            val coordinates = section.map { it.point }
            legs.add(Leg(line.mode, line.name, section.first().name, section.last().name, direction,
                stops = section.drop(1).dropLast(1).map { it.name }, stopCount = section.size - 1,
                meters = meters, minutes = (elapsed + 59) / 60,
                path = coordinates, color = line.color, stationPoints = coordinates))
            waiting += line.waitSeconds / 60 + if (ride.previous == null) 0 else 2
            previous = section.last()
        }
        walkTo(end, false)
        return Journey(legs, legs.sumOf { it.minutes } + waiting, "离线换乘",
            note = "站间连线示意，虚线接驳按直线估算。出入口请以现场为准。含约 $waiting 分钟候车及换乘，请核对实际班次。")
    }
}
