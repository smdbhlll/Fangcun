package org.fangcun.map

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.roundToInt

// AMap uses [] rather than null for many missing fields.
internal fun JSONObject?.text(field: String): String = (this?.opt(field) as? String)?.trim().orEmpty()

private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject?.objects(field: String): List<JSONObject> = this?.optJSONArray(field)?.objects().orEmpty()

internal fun gcjPoint(lat: Double, lon: Double): Point? {
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return null
    return Coords.fromGcj(Point(lat, lon))
}

internal fun parseLngLat(value: String): Point? {
    val comma = value.indexOf(',')
    if (comma < 1) return null
    val lon = value.substring(0, comma).toDoubleOrNull() ?: return null
    val lat = value.substring(comma + 1).toDoubleOrNull() ?: return null
    return gcjPoint(lat, lon)
}

private fun String.points(): List<Point> = splitToSequence(';').mapNotNull(::parseLngLat).toList()

// Tencent transmits one absolute lat/lon pair followed by deltas in millionths of a degree.
private fun JSONObject.tencentPath(): List<Point> {
    val coords = optJSONArray("polyline") ?: return emptyList()
    var lat = coords.optDouble(0)
    var lon = coords.optDouble(1)
    return buildList {
        for (index in 0 until coords.length() - 1 step 2) {
            if (index != 0) {
                lat += coords.optDouble(index) / 1_000_000
                lon += coords.optDouble(index + 1) / 1_000_000
            }
            add(gcjPoint(lat, lon) ?: break)
        }
    }
}

private fun JSONObject.seconds(provider: Provider, field: String = "duration"): Int {
    val duration = optJSONObject("cost")?.optDouble(field, 0.0) ?: optDouble(field, 0.0)
    if (!duration.isFinite() || duration <= 0) return 0
    return (if (provider == Provider.TENCENT) duration * 60 else duration).roundToInt()
}

private fun JSONObject.minutes(provider: Provider, field: String = "duration") = ceil(seconds(provider, field) / 60.0).toInt()

private fun JSONObject.fare(provider: Provider): String {
    val value = optDouble(if (provider == Provider.AMAP) "cost" else "price")
    if (!value.isFinite() || value <= 0) return ""
    val yuan = if (provider == Provider.TENCENT) value / 100 else value
    return yuan.toBigDecimal().stripTrailingZeros().toPlainString() + "元"
}

private fun JSONObject.lineColor(): Int {
    val hex = text("line_color").removePrefix("#")
    if (hex.length != 6) return 0
    return hex.toIntOrNull(16)?.or(0xff000000.toInt()) ?: 0
}

private val htmlTags = Regex("<[^>]+>")

private fun JSONObject.instruction(): String = text("instruction").ifBlank { text("instructions") }
    .replace(htmlTags, "").trim()

internal fun MutableList<Point>.appendSection(section: List<Point>): Int {
    val shared = lastOrNull() == section.first()
    val start = if (shared) lastIndex else size
    addAll(if (shared) section.drop(1) else section)
    return start
}

private fun JSONObject.roadLeg(provider: Provider, mode: RouteMode = RouteMode.WALK): Leg {
    val sections = objects("steps").ifEmpty { listOf(this) }
    val path = mutableListOf<Point>()
    val steps = mutableListOf<RoadStep>()
    val traffic = mutableListOf<TrafficSpan>()
    if (provider == Provider.TENCENT) path.addAll(tencentPath())
    for ((index, section) in sections.withIndex()) {
        val start = if (provider == Provider.TENCENT) {
            // Tencent indexes the flat array of alternating latitude and longitude values.
            val offset = section.optJSONArray("polyline_idx")?.optInt(0, -1) ?: -1
            if (offset < 0 && index > 0) continue
            offset.coerceAtLeast(0) / 2
        } else {
            val shape = section.text(if (provider == Provider.AMAP) "polyline" else "path").points()
            if (shape.isEmpty()) continue
            val first = path.appendSection(shape)
            if (mode == RouteMode.DRIVE) {
                if (provider == Provider.AMAP) {
                    val pieces = section.objects("tmcs").map { TrafficPiece(it.text("status"), it.text("polyline").points()) }
                    traffic.addAll(amapTraffic(shape, first, pieces))
                } else traffic.addAll(baiduTraffic(shape, first, section.objects("traffic_condition")))
            }
            first
        }
        val previous = sections.getOrNull(index - 1)
        val turn = when (provider) {
            Provider.AMAP -> previous?.optJSONObject("navi").text("action").ifBlank { previous.text("action") }
            Provider.TENCENT -> previous.text("act_desc")
            Provider.BAIDU -> ""
        }
        val road = section.text("road").ifBlank { section.text("road_name") }
        val instruction = section.instruction().ifBlank {
            if (mode.vehicle) {
                val along = if (road.isBlank()) "" else "沿$road"
                val meters = section.optInt("distance", section.optInt("step_distance"))
                val verb = if (mode.cycling) "骑行" else "行驶"
                "$turn$along$verb" + if (meters > 0) distance(meters) else ""
            } else ""
        }
        val dismount = mode.cycling && ("推行" in instruction || "推车" in instruction)
        if (start in path.indices) steps.add(RoadStep(start, instruction, turn, road, dismount))
    }
    if (mode == RouteMode.DRIVE && provider == Provider.TENCENT) {
        traffic.addAll(tencentTraffic(path, objects("speed")))
    }
    return Leg(
        mode.roadMode, mode.label, meters = optInt("distance"), minutes = minutes(provider), path = path,
        instructions = if (mode.vehicle) steps.map { it.instruction } else sections.map { it.instruction() }.filter { it.isNotBlank() },
        steps = steps, traffic = traffic
    )
}

internal fun parseJourneys(provider: Provider, response: JSONObject, mode: RouteMode): List<Journey> {
    val result = response.optJSONObject(if (provider == Provider.AMAP) "route" else "result") ?: return emptyList()
    val field = when {
        provider != Provider.AMAP -> "routes"
        mode != RouteMode.TRANSIT -> "paths"
        else -> "transits"
    }
    val crossCity = result.optJSONObject("origin").text("city_name") != result.optJSONObject("destination").text("city_name")
    return result.objects(field).mapNotNull { route ->
        val legs = when {
            mode != RouteMode.TRANSIT -> listOf(route.roadLeg(provider, mode))
            provider == Provider.AMAP -> amapTransit(route)
            provider == Provider.BAIDU -> baiduTransit(route, crossCity)
            else -> tencentTransit(route)
        } ?: return@mapNotNull null
        if (legs.isEmpty() || (mode == RouteMode.TRANSIT && legs.all { it.mode == Mode.WALK })) return@mapNotNull null
        val durationSeconds = route.seconds(provider).takeIf { it > 0 } ?: legs.sumOf { it.minutes } * 60
        val minutes = ceil(durationSeconds / 60.0).toInt()
        if (mode.vehicle) {
            val leg = legs.single()
            if (leg.path.size < 2 || leg.path.all { it == leg.path.first() } || leg.steps.isEmpty()) return@mapNotNull null
            val note = if (mode.cycling) route.text("restrictions_info").replace('|', '、') else ""
            return@mapNotNull Journey(legs, minutes, provider.label, note = note, durationSeconds = durationSeconds)
        }
        if (mode == RouteMode.WALK && legs.single().meters <= 0 && legs.single().path.isEmpty()) return@mapNotNull null
        val note = route.objects("emergency").map { it.text("ldescription") }.filter { it.isNotEmpty() }
        Journey(legs, minutes, provider.label, route.fare(provider), note.joinToString(" · "), durationSeconds)
    }
}

private fun JSONObject.gate(field: String): Gate? {
    val gate = optJSONObject(field) ?: return null
    val name = gate.text("name").ifBlank { gate.text("title") }
    if (name.isBlank()) return null
    return Gate(name, parseLngLat(gate.text("location")) ?: gate.stationPoint())
}

private fun amapTransit(route: JSONObject): List<Leg>? {
    val legs = mutableListOf<Leg>()
    for (segment in route.objects("segments")) {
        val walk = segment.optJSONObject("walking")?.roadLeg(Provider.AMAP)
        if (walk != null && (walk.meters > 0 || walk.path.isNotEmpty())) {
            val entry = segment.optJSONObject("entrance").text("name")
            val exit = segment.optJSONObject("exit").text("name")
            val instructions = buildList {
                if (exit.isNotEmpty()) add("从$exit 出站")
                addAll(walk.instructions)
                if (entry.isNotEmpty()) add("从$entry 进站")
            }
            legs.add(walk.copy(instructions = instructions, entrance = segment.gate("entrance"), exit = segment.gate("exit")))
        }
        // Multiple buslines in a segment are alternatives for the same journey leg.
        val bus = segment.optJSONObject("bus").objects("buslines").firstOrNull()
        val rail = segment.optJSONObject("railway")?.takeIf { it.text("trip").isNotBlank() || it.text("name").isNotBlank() }
        if ((segment.optJSONObject("taxi")?.optInt("distance") ?: 0) > 0) return null
        val line = bus ?: rail ?: continue
        val from = line.optJSONObject("departure_stop")
        val to = line.optJSONObject("arrival_stop")
        val name = line.text("name")
        val type = line.text("type")
        val mode = when {
            rail != null -> Mode.RAIL
            "地铁" in type || "轨道交通" in type || "地铁" in name || "轻轨" in type -> Mode.METRO
            else -> Mode.BUS
        }
        val stops = line.objects(if (rail == null) "via_stops" else "via_stop")
        val stopNames = stops.map { it.text("name") }.filter { it.isNotBlank() }
        val path = line.text("polyline").points().ifEmpty {
            (listOf(from) + stops + to).mapNotNull { parseLngLat(it.text("location")) }
        }
        val title = line.text("trip").ifBlank { if ("--" in name) name.substringBeforeLast('(') else name }
        val direction = name.substringAfterLast("--", "").substringBefore(')').removeSuffix("方向")
        if (title.isBlank() || from.text("name").isBlank() || to.text("name").isBlank()) return null
        legs.add(Leg(
            mode, title, from.text("name"), to.text("name"), direction, stopNames,
            stopCount = maxOf(stopNames.size, line.optInt("via_num")) + 1,
            meters = line.optInt("distance"), minutes = line.minutes(Provider.AMAP, if (rail == null) "duration" else "time"),
            path = path,
            stationPoints = (listOf(from) + stops + to).map { parseLngLat(it.text("location")) }
        ))
    }
    return legs
}

private fun baiduTransit(route: JSONObject, crossCity: Boolean): List<Leg>? {
    val steps = route.optJSONArray("steps") ?: return null
    val legs = mutableListOf<Leg>()
    for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i)
        val options = steps.optJSONArray(i)?.objects() ?: step.objects("schemes").ifEmpty { listOfNotNull(step) }
        if (options.isEmpty()) return null
        // In-city: alternatives. Intercity: consecutive sub-steps to/from the main station.
        for (section in if (crossCity) options else options.take(1)) {
            val vehicle = section.optJSONObject("vehicle_info") ?: return null
            val type = vehicle.optInt("type")
            if (type == 5) {
                legs.add(section.roadLeg(Provider.BAIDU))
                continue
            }
            val line = vehicle.optJSONObject("detail") ?: return null
            val mode = when (type) {
                1 -> Mode.RAIL
                3 -> if (line.optInt("type") in setOf(1, 12, 13, 14)) Mode.METRO else Mode.BUS
                6 -> Mode.BUS
                else -> return null
            }
            val from = line.text("on_station").ifBlank { line.text("departure_station") }
            val to = line.text("off_station").ifBlank { line.text("arrive_station") }
            if (from.isBlank() || to.isBlank() || line.text("name").isBlank()) return null
            legs.add(Leg(
                mode, line.text("name"), from, to, line.optJSONObject("end_info").text("end_name").removeSuffix("方向"),
                stopCount = line.optInt("stop_num"), meters = section.optInt("distance"),
                minutes = section.minutes(Provider.BAIDU), path = section.text("path").points(),
                instructions = listOf(section.instruction()).filter { it.isNotBlank() }, color = line.lineColor(),
                stationPoints = listOf(section.stationPoint("start_location"), section.stationPoint("end_location"))
            ))
        }
    }
    return legs
}

private fun JSONObject.stationPoint(field: String = "location"): Point? {
    val p = optJSONObject(field) ?: return null
    return gcjPoint(p.optDouble("lat"), p.optDouble("lng"))
}

private fun tencentTransit(route: JSONObject): List<Leg>? {
    val legs = mutableListOf<Leg>()
    for (step in route.objects("steps")) {
        if (step.text("mode") == "WALKING") {
            legs.add(step.roadLeg(Provider.TENCENT))
            continue
        }
        val line = step.objects("lines").firstOrNull() ?: return null
        if (line.optInt("running_status") == 303) return null
        val mode = when (line.text("vehicle").uppercase()) {
            "SUBWAY" -> Mode.METRO
            "BUS" -> Mode.BUS
            "RAIL" -> Mode.RAIL
            else -> return null
        }
        val getOn = line.optJSONObject("geton") ?: return null
        val getOff = line.optJSONObject("getoff") ?: return null
        val from = getOn.text("title")
        val to = getOff.text("title")
        if (from.isBlank() || to.isBlank() || line.text("title").isBlank()) return null
        val intermediate = line.objects("stations").filter { it.text("title").isNotBlank() }
            .dropWhile { it.text("title") == from }.dropLastWhile { it.text("title") == to }
        val stops = intermediate.map { it.text("title") }
        val instructions = buildList {
            val entry = getOn.optJSONObject("exit").text("title")
            val exit = getOff.optJSONObject("exit").text("title")
            if (entry.isNotBlank()) add("从$entry 进站")
            if (exit.isNotBlank()) add("从$exit 出站")
            when (line.optInt("running_status")) {
                301 -> add("可能错过末班车")
                302 -> add("首班车尚未发出")
            }
        }
        legs.add(Leg(
            mode, line.text("title"), from, to, line.optJSONObject("destination").text("title").removeSuffix("方向"),
            stops, stopCount = if (stops.isEmpty()) line.optInt("station_count").coerceAtLeast(1) else stops.size + 1,
            meters = line.optInt("distance"), minutes = line.minutes(Provider.TENCENT),
            path = line.tencentPath(), instructions = instructions, color = line.lineColor(),
            entrance = getOn.gate("exit"), exit = getOff.gate("exit"),
            stationPoints = (listOf(getOn) + intermediate + getOff).map { it.stationPoint() }
        ))
    }
    return legs
}
