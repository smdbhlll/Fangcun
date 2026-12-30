package org.fangcun.map

import android.content.Context
import com.amap.api.services.core.AMapException
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.ServiceSettings
import com.amap.api.services.poisearch.PoiSearchV2
import com.amap.api.services.route.BusPath
import com.amap.api.services.route.DrivePath
import com.amap.api.services.route.RidePath
import com.amap.api.services.route.RouteBusLineItem
import com.amap.api.services.route.RouteRailwayItem
import com.amap.api.services.route.RouteSearch
import com.amap.api.services.route.WalkPath
import java.io.IOException
import kotlin.math.ceil

/** Use the Android search SDK when the user has configured only an Android key. */
internal class AmapServices(private val context: Context, key: String) : MapService {
    init {
        ServiceSettings.updatePrivacyShow(context, true, true)
        ServiceSettings.updatePrivacyAgree(context, true)
        ServiceSettings.getInstance().apply {
            setApiKey(key)
            setProtocol(ServiceSettings.HTTPS)
        }
    }

    private fun <T> request(block: () -> T): T = try {
        block()
    } catch (error: AMapException) {
        when (error.errorCode) {
            AMapException.CODE_AMAP_CLIENT_UNKNOWHOST_EXCEPTION,
            AMapException.CODE_AMAP_CLIENT_NETWORK_EXCEPTION,
            AMapException.CODE_AMAP_CLIENT_SOCKET_TIMEOUT_EXCEPTION -> throw IOException("无法连接高德，请检查网络后重试")
        }
        throw IOException("高德查询失败（${error.errorCode}），请检查网络、Android Key 和服务权限")
    } catch (_: Exception) {
        // The SDK may include the request and its key in an exception message.
        throw IOException("高德查询失败，请稍后重试")
    }

    override fun nearbyStops(center: Point) = search("", center, "")
        .filter { center.distanceTo(it.point) <= 1000 }.sortedBy { center.distanceTo(it.point) }.take(8)

    override fun parking(center: Point) = places("停车场", center, "", 3000)

    override fun search(query: String, center: Point, city: String) = places(query, center, city, if (query.isEmpty()) 1000 else null)

    private fun places(query: String, center: Point, city: String, radius: Int?): List<Place> = request {
        val types = if (query.isEmpty()) "150500|150700" else ""
        val params = PoiSearchV2.Query(query, types, city).apply {
            pageSize = 20
            location = center.sdkPoint()
        }
        val search = PoiSearchV2(context, params)
        if (radius != null) search.bound = PoiSearchV2.SearchBound(center.sdkPoint(), radius, true)
        search.searchPOI()?.pois.orEmpty().mapNotNull { poi ->
            val point = poi.latLonPoint.position() ?: return@mapNotNull null
            val name = poi.title?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val area = Region(poi.provinceName.orEmpty(), poi.cityName.orEmpty(), poi.adName.orEmpty())
            Place(name, point, area.city.removeSuffix("市"), poi.snippet.orEmpty(), area)
        }
    }

    override fun routes(start: Place, end: Place, city: String, mode: RouteMode,
                        preference: RoutePreference): List<Journey> {
        if (mode == RouteMode.EBIKE) throw IOException("电动车路线需要高德 Web 服务密钥")
        val originCity = start.city.ifBlank { city }
        if (mode == RouteMode.TRANSIT && originCity.isBlank()) throw IOException("请先选择出发城市")
        val plans = request {
            val service = RouteSearch(context)
            val pair = RouteSearch.FromAndTo(start.point.sdkPoint(), end.point.sdkPoint())
            if (mode == RouteMode.DRIVE) {
                val strategy = when (preference) {
                    RoutePreference.DEFAULT -> RouteSearch.DRIVING_MULTI_STRATEGY_FASTEST_SHORTEST_AVOID_CONGESTION
                    RoutePreference.AVOID -> RouteSearch.DRIVING_MULTI_CHOICE_AVOID_CONGESTION
                    else -> RouteSearch.DRIVING_MULTI_STRATEGY_FASTEST_SHORTEST
                }
                val query = RouteSearch.DriveRouteQuery(pair, strategy, null, null, null)
                    .apply { extensions = "all" }
                service.calculateDriveRoute(query)?.paths.orEmpty().mapNotNull { it.journey() }
            } else if (mode == RouteMode.BIKE) {
                val query = RouteSearch.RideRouteQuery(pair).apply { extensions = "all" }
                service.calculateRideRoute(query)?.paths.orEmpty().mapNotNull { it.journey() }
            } else if (mode == RouteMode.WALK) {
                val query = RouteSearch.WalkRouteQuery(pair).apply { extensions = "all" }
                service.calculateWalkRoute(query)?.paths.orEmpty().mapNotNull { path ->
                    val leg = path.leg() ?: return@mapNotNull null
                    Journey(listOf(leg), leg.minutes, Provider.AMAP.label, durationSeconds = path.duration.toInt())
                }
            } else {
                val strategy = when (preference) {
                    RoutePreference.FEWER_TRANSFERS -> RouteSearch.BUS_LEASE_CHANGE
                    RoutePreference.LESS_WALK -> RouteSearch.BUS_LEASE_WALK
                    else -> RouteSearch.BUS_DEFAULT
                }
                val query = RouteSearch.BusRouteQuery(pair, strategy, originCity, 0).apply {
                    extensions = "all"
                    if (end.city.isNotEmpty() && end.city.removeSuffix("市") != originCity.removeSuffix("市")) {
                        setCityd(end.city)
                    }
                }
                service.calculateBusRoute(query)?.paths.orEmpty().mapNotNull { it.journey() }
            }
        }
        return preference.rank(plans)
    }
}

private fun Point.sdkPoint() = Coords.toGcj(this).let { LatLonPoint(it.lat, it.lon) }
private fun LatLonPoint?.position() = this?.let { gcjPoint(it.latitude, it.longitude) }
private fun Number.minutes() = ceil(toDouble() / 60).toInt().coerceAtLeast(0)

internal fun DrivePath.journey() = roadJourney(Mode.DRIVE, strategy.orEmpty().ifBlank { "驾车" },
    distance.toInt(), duration.toInt(), steps.orEmpty().map { step ->
        val traffic = step.getTMCs().orEmpty().map { tmc ->
            TrafficPiece(tmc.status.orEmpty(), tmc.polyline.orEmpty().mapNotNull { it.position() })
        }
        Section(step.polyline, step.instruction, step.action, step.road, traffic)
    })

internal fun RidePath.journey() = roadJourney(Mode.BIKE, "自行车", distance.toInt(), duration.toInt(),
    steps.orEmpty().map { Section(it.polyline, it.instruction, it.action, it.road) })

private class Section(val polyline: List<LatLonPoint>?, val instruction: String?, val action: String?, val road: String?,
                      val traffic: List<TrafficPiece> = emptyList())

private fun roadJourney(mode: Mode, title: String, meters: Int, seconds: Int, sections: List<Section>): Journey? {
    val shape = mutableListOf<Point>()
    val turns = mutableListOf<RoadStep>()
    val traffic = mutableListOf<TrafficSpan>()
    for ((index, section) in sections.withIndex()) {
        val points = section.polyline.orEmpty().mapNotNull { it.position() }
        if (points.isEmpty()) return null
        val first = shape.appendSection(points)
        traffic.addAll(amapTraffic(points, first, section.traffic))
        val turn = sections.getOrNull(index - 1)?.action.orEmpty()
        val instruction = section.instruction.orEmpty()
        val dismount = mode == Mode.BIKE && ("推行" in instruction || "推车" in instruction)
        turns.add(RoadStep(first, instruction, turn, section.road.orEmpty(), dismount))
    }
    if (shape.size < 2 || shape.all { it == shape.first() }) return null
    val leg = Leg(mode, title, meters = meters, minutes = seconds.minutes(),
        path = shape, instructions = turns.map { it.instruction }.filter { it.isNotBlank() }, steps = turns, traffic = traffic)
    return Journey(listOf(leg), leg.minutes, Provider.AMAP.label, durationSeconds = seconds)
}

internal fun WalkPath.leg(exit: String? = null, entrance: String? = null): Leg? {
    val shape = mutableListOf<Point>()
    val turns = mutableListOf<RoadStep>()
    val instructions = mutableListOf<String>()
    if (!exit.isNullOrBlank()) instructions.add("从$exit 出站")
    val sections = steps.orEmpty()
    for ((index, section) in sections.withIndex()) {
        val label = section.instruction.orEmpty()
        if (label.isNotBlank()) instructions.add(label)
        val points = section.polyline.orEmpty().mapNotNull { it.position() }
        if (points.isEmpty()) continue
        val first = shape.appendSection(points)
        turns.add(RoadStep(first, label, sections.getOrNull(index - 1)?.action.orEmpty(), section.road.orEmpty()))
    }
    if (!entrance.isNullOrBlank()) instructions.add("从$entrance 进站")
    if (shape.isEmpty()) shape.addAll(polyline.orEmpty().mapNotNull { it.position() })
    if (distance <= 0 && shape.isEmpty()) return null
    return Leg(Mode.WALK, "步行", meters = distance.toInt(), minutes = duration.minutes(), path = shape,
        instructions = instructions, steps = turns)
}

internal fun BusPath.journey(): Journey? {
    val legs = mutableListOf<Leg>()
    for (step in steps.orEmpty()) {
        if ((step.taxi?.distance ?: 0f) > 0) return null
        step.walk?.leg(step.exit?.name, step.entrance?.name)?.let { walk ->
            fun gate(door: com.amap.api.services.route.Doorway?) = door?.name?.takeIf { it.isNotBlank() }
                ?.let { Gate(it, door.latLonPoint.position()) }
            legs.add(walk.copy(entrance = gate(step.entrance), exit = gate(step.exit)))
        }
        val bus = step.busLines?.firstOrNull()
        val train = step.railway
        when {
            bus != null -> legs.add(bus.leg() ?: return null)
            train != null -> legs.add(train.leg() ?: return null)
        }
    }
    if (legs.all { it.mode == Mode.WALK }) return null
    val fare = if (cost > 0 && cost.isFinite()) cost.toBigDecimal().stripTrailingZeros().toPlainString() + "元" else ""
    val minutes = duration.minutes().takeIf { it > 0 } ?: legs.sumOf { it.minutes }
    val seconds = duration.toInt().takeIf { it > 0 } ?: minutes * 60
    return Journey(legs, minutes, Provider.AMAP.label, fare, durationSeconds = seconds)
}

private fun RouteBusLineItem.leg(): Leg? {
    val from = departureBusStation ?: return null
    val to = arrivalBusStation ?: return null
    val name = busLineName.orEmpty()
    if (name.isBlank() || from.busStationName.isNullOrBlank() || to.busStationName.isNullOrBlank()) return null
    val type = busLineType.orEmpty()
    val mode = if ("地铁" in name || "地铁" in type || "轨道交通" in type || "轻轨" in type) Mode.METRO else Mode.BUS
    val via = passStations.orEmpty()
    val stations = (listOf(from) + via + to).map { it.latLonPoint.position() }
    val title = if ("--" in name) name.substringBeforeLast('(') else name
    val direction = name.substringAfterLast("--", "").substringBefore(')').removeSuffix("方向")
    return Leg(mode, title, from.busStationName, to.busStationName, direction, via.map { it.busStationName.orEmpty() },
        maxOf(via.size, passStationNum) + 1, distance.toInt(), duration.minutes(),
        polyline.orEmpty().mapNotNull { it.position() }.ifEmpty { stations.filterNotNull() }, stationPoints = stations)
}

private fun RouteRailwayItem.leg(): Leg? {
    val from = departurestop ?: return null
    val to = arrivalstop ?: return null
    val title = trip.orEmpty().ifBlank { name.orEmpty() }
    if (title.isBlank() || from.name.isNullOrBlank() || to.name.isNullOrBlank()) return null
    val via = viastops.orEmpty()
    val stations = (listOf(from) + via + to).map { it.location.position() }
    return Leg(Mode.RAIL, title, from.name, to.name, stops = via.map { it.name.orEmpty() }, stopCount = via.size + 1,
        meters = distance.toInt(), minutes = time?.toIntOrNull()?.minutes() ?: 0,
        path = stations.filterNotNull(), stationPoints = stations)
}
