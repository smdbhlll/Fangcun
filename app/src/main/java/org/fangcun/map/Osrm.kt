package org.fangcun.map

import android.net.Uri
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

fun distance(meters: Int) = if (meters < 1000) "$meters 米" else String.format(Locale.CHINA, "%.1f 公里", meters / 1000.0)
fun Point.coords() = String.format(Locale.US, "%.6f,%.6f", lat, lon)

fun routeUri(service: Provider, start: Place, end: Place, city: String, mode: RouteMode): Uri {
    val profile = when (mode) {
        RouteMode.BIKE, RouteMode.EBIKE -> error("外部链接不支持骑行")
        RouteMode.TRANSIT -> "bus"
        RouteMode.WALK -> "walk"
        RouteMode.DRIVE -> if (service == Provider.AMAP) "car" else "drive"
    }
    fun Place.amap(): String {
        val p = Coords.toGcj(point)
        return String.format(Locale.US, "%.6f,%.6f,%s", p.lon, p.lat, name.replace(',', '，'))
    }
    return when (service) {
        Provider.AMAP -> Uri.parse("https://uri.amap.com/navigation").buildUpon()
            .appendQueryParameter("from", start.amap()).appendQueryParameter("to", end.amap())
            .appendQueryParameter("mode", profile).appendQueryParameter("src", "org.fangcun.map")
        Provider.TENCENT -> Uri.parse("https://apis.map.qq.com/uri/v1/routeplan").buildUpon()
            .appendQueryParameter("type", profile).appendQueryParameter("coord_type", "1")
            .appendQueryParameter("from", start.name).appendQueryParameter("fromcoord", start.point.coords())
            .appendQueryParameter("to", end.name).appendQueryParameter("tocoord", end.point.coords())
            .appendQueryParameter("referer", "方寸")
        Provider.BAIDU -> Uri.parse("https://api.map.baidu.com/direction").buildUpon()
            .appendQueryParameter("origin", "latlng:${start.point.coords()}|name:${start.name}")
            .appendQueryParameter("destination", "latlng:${end.point.coords()}|name:${end.name}")
            .appendQueryParameter("region", start.city.ifBlank { city }).appendQueryParameter("coord_type", "wgs84")
            .appendQueryParameter("mode", when (mode) {
                RouteMode.TRANSIT -> "transit"
                RouteMode.WALK -> "walking"
                else -> "driving"
            })
            .appendQueryParameter("output", "html").appendQueryParameter("src", "webapp.fangcun.map")
    }.build()
}

internal fun Storage.roadRoutes(provider: Provider?, start: Place, end: Place, mode: RouteMode,
                                preference: RoutePreference): List<Journey> {
    require(mode != RouteMode.TRANSIT)
    return if (provider == null) preference.rank(Osrm.routes(start, end, mode))
    else online(provider).routes(start, end, start.city, mode, preference)
}

/** All FOSSGIS profiles share one rate limit. Only identical requests share a result. */
internal object Osrm {
    class Cooldown(val delayMillis: Long) : IOException()
    private var previous: Triple<Place, Place, RouteMode>? = null
    private var cached = emptyList<Journey>()
    private var sentAt = -6000L

    internal fun routeUrl(start: Place, end: Place, mode: RouteMode): URL {
        val profile = when (mode) {
            RouteMode.DRIVE -> "car"
            RouteMode.BIKE -> "bike"
            RouteMode.WALK -> "foot"
            else -> error("OSRM 不支持该出行方式")
        }
        val coords = listOf(start, end).joinToString(";") {
            String.format(Locale.US, "%.6f,%.6f", it.point.lon, it.point.lat)
        }
        return URL("https://routing.openstreetmap.de/routed-$profile/route/v1/driving/$coords" +
            "?overview=full&geometries=geojson&steps=true&radiuses=150;150&alternatives=true")
    }

    @Synchronized fun routes(start: Place, end: Place, mode: RouteMode): List<Journey> {
        val key = Triple(start, end, mode)
        if (previous == key) return cached
        val elapsed = SystemClock.elapsedRealtime() - sentAt
        if (elapsed < 6000) throw Cooldown(6000 - elapsed)
        val connection = routeUrl(start, end, mode).openConnection() as HttpsURLConnection
        val journeys = try {
            connection.connectTimeout = 6000
            connection.readTimeout = 10000
            connection.setRequestProperty("User-Agent", "Fangcun/1.2.0 (Android; org.fangcun.map)")
            sentAt = SystemClock.elapsedRealtime()
            if (connection.responseCode == 400) throw IllegalArgumentException("未找到附近可通行的道路，请调整选点")
            val result = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            parseRoutes(result, start, end, mode)
        } catch (_: IOException) {
            throw IOException("${mode.label}服务暂时无法连接，可重试或切换服务")
        } catch (_: org.json.JSONException) {
            throw IOException("${mode.label}路线数据不完整，请重新查询")
        } finally {
            connection.disconnect()
        }
        previous = key
        cached = journeys
        return journeys
    }

    internal fun parse(result: JSONObject, start: Place, end: Place, mode: RouteMode) =
        parseRoutes(result, start, end, mode).first()

    internal fun parseRoutes(result: JSONObject, start: Place, end: Place, mode: RouteMode): List<Journey> {
        val routes = result.objects("routes")
        require(routes.isNotEmpty()) { "没有找到可通行的${mode.label}路线" }
        return routes.map { parseRoute(it, start, end, mode) }.distinctBy { it.legs.single().path }
    }

    private fun parseRoute(route: JSONObject, start: Place, end: Place, mode: RouteMode): Journey {
        val geometry = route.getJSONObject("geometry").getJSONArray("coordinates")
        val path = (0 until geometry.length()).map { geometry.getJSONArray(it).point() }
        require(path.size >= 2 && path.any { it != path.first() }) { "起终点匹配到同一道路位置，请重新选点" }
        val driving = mode == RouteMode.DRIVE
        val steps = mutableListOf<RoadStep>()
        val guides = mutableListOf<LaneGuide>()
        var cursor = 0
        for (step in route.objects("legs").firstOrNull().objects("steps")) {
            val move = step.getJSONObject("maneuver")
            if (move.text("type") == "arrive") continue
            val point = move.getJSONArray("location").point()
            val index = (cursor until path.size).firstOrNull { path[it] == point } ?: continue
            cursor = index + 1
            val exitRamp = driving && move.text("type") == "off ramp"
            val action = maneuver(move) + if (exitRamp) step.exitDirections() else ""
            val road = step.text("name").ifBlank { step.text("ref") }
            val along = if (road.isBlank()) "" else "沿$road"
            val dismount = mode.cycling && step.text("mode") in listOf("pushing bike", "walking")
            val verb = when {
                dismount -> "下车推行"
                mode.cycling -> "骑行"
                driving -> "行驶"
                else -> "步行"
            }
            val meters = distance(step.optDouble("distance", 0.0).roundToInt())
            val branches = if (driving) step.intersectionBearings(point) else emptyList()
            steps.add(RoadStep(index, "$action，$along$verb $meters", action, road, dismount, branches, exitRamp))
            if (driving) collectLanes(step, path, index, guides)
        }
        val seconds = route.getDouble("duration")
        val minutes = (seconds / 60).roundToInt().coerceAtLeast(1)
        val leg = Leg(mode.roadMode, mode.label, start.name, end.name,
            meters = route.getDouble("distance").roundToInt(), minutes = minutes, path = path,
            instructions = steps.map { it.instruction }, steps = steps, laneGuides = guides)
        val note = when {
            driving -> "按附近可通车道路规划，未计实时路况。请以沿途标志为准。"
            mode.cycling -> "按附近可骑行道路规划，请留意沿途禁行和推行标志。"
            else -> "起终点按附近道路匹配，请留意实际出入口。"
        }
        return Journey(listOf(leg), minutes, "OSRM · FOSSGIS", note = note, durationSeconds = seconds.roundToInt())
    }

    private fun JSONArray.point() = Point(getDouble(1), getDouble(0)).also {
        require(it.lat in -90.0..90.0 && it.lon in -180.0..180.0) { "路线坐标无效" }
    }

    private val compass = listOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")
    private val turns = mapOf("right" to "右转", "left" to "左转", "slight right" to "向右前方",
        "slight left" to "向左前方", "sharp right" to "向右后方", "sharp left" to "向左后方", "uturn" to "掉头")

    private fun maneuver(move: JSONObject): String {
        val turn = turns[move.text("modifier")].orEmpty()
        return when (move.text("type")) {
            "depart" -> "向" + compass[((move.optInt("bearing_after") + 22) / 45) % 8] + "出发"
            "roundabout", "rotary", "roundabout turn" -> {
                val exit = move.optInt("exit")
                if (exit > 0) "进入环岛，从第 $exit 个出口驶出" else "进入环岛"
            }
            "exit roundabout", "exit rotary" -> "离开环岛"
            "on ramp" -> turn + "进入匝道"
            "off ramp" -> turn + "驶出主路"
            "merge" -> turn + "汇入主路"
            else -> turn.ifBlank { "直行" }
        }
    }

    private fun JSONObject.exitDirections() = buildString {
        val exit = text("exits").trim().replace(";", "、")
        val destination = text("destinations").substringBefore(';').trim()
        if (exit.isNotEmpty()) {
            append("，经" + exit)
            if (!exit.endsWith("出口")) append("出口")
        }
        if (destination.isNotEmpty()) append("，往" + destination)
    }

    private val arrows = mapOf("left" to "←", "slight left" to "↖", "sharp left" to "↙",
        "right" to "→", "slight right" to "↗", "sharp right" to "↘", "straight" to "↑", "uturn" to "↶")

    private fun JSONObject.intersectionBearings(point: Point): List<Int> {
        val junction = objects("intersections").firstOrNull() ?: return emptyList()
        val xy = junction.optJSONArray("location") ?: return emptyList()
        if (xy.optDouble(1) != point.lat || xy.optDouble(0) != point.lon) return emptyList()
        val bearings = junction.optJSONArray("bearings") ?: return emptyList()
        return (0 until bearings.length()).map { bearings.optInt(it, -1) }.filter { it in 0..359 }
    }

    // A step can contain several lane decisions before the next maneuver.
    private fun collectLanes(step: JSONObject, path: List<Point>, start: Int, guides: MutableList<LaneGuide>) {
        var cursor = start
        for (intersection in step.objects("intersections")) {
            val array = intersection.optJSONArray("lanes") ?: continue
            val rows = intersection.objects("lanes")
            if (rows.size < 2 || rows.size != array.length()) continue
            if (rows.any { it.opt("valid") !is Boolean } || rows.none { it.optBoolean("valid") }) continue
            val xy = intersection.optJSONArray("location") ?: continue
            val point = Point(xy.optDouble(1), xy.optDouble(0))
            val index = (cursor until path.size).firstOrNull { path[it] == point } ?: continue
            cursor = index + 1
            val lanes = rows.map { row ->
                val directions = row.optJSONArray("indications") ?: JSONArray()
                val symbols = (0 until directions.length()).mapNotNull { arrows[directions.optString(it)] }
                Lane(symbols.distinct().joinToString("").ifBlank { "–" }, row.optBoolean("valid"))
            }
            guides.add(LaneGuide(index, lanes))
        }
    }
}
