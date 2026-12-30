package org.fangcun.map

import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.route.RidePath
import com.amap.api.services.route.RideStep
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CyclingTest {
    private val start = Place("起点", Point(40.0, 116.0))
    private val end = Place("公园", Point(40.003, 116.003))

    @Test fun profilesDistinguishBicyclesFromElectricBicycles() {
        val osrm = Osrm.routeUrl(start, end, RouteMode.BIKE)
        assertTrue(osrm.path.startsWith("/routed-bike/"))
        assertTrue(osrm.query.contains("alternatives=true"))
        assertThrows(IllegalStateException::class.java) { Osrm.routeUrl(start, end, RouteMode.EBIKE) }
        fun url(provider: Provider, mode: RouteMode) = Online(provider, "test").routeUrl(
            start, end, "北京", mode, RoutePreference.SHORT)
        assertEquals("/v5/direction/bicycling", url(Provider.AMAP, RouteMode.BIKE).path)
        assertEquals("/v5/direction/electrobike", url(Provider.AMAP, RouteMode.EBIKE).path)
        assertTrue(url(Provider.BAIDU, RouteMode.BIKE).query.contains("riding_type=0"))
        assertTrue(url(Provider.BAIDU, RouteMode.EBIKE).query.contains("riding_type=1"))
        assertEquals("/ws/direction/v1/bicycling/", url(Provider.TENCENT, RouteMode.BIKE).path)
        assertEquals("/ws/direction/v1/ebicycling/", url(Provider.TENCENT, RouteMode.EBIKE).path)
    }

    @Test fun alternativesAndDismountStepsSurviveNavigationAndRerouting() {
        val response = JSONObject("""{"routes":[{"duration":126,"distance":550,
            "geometry":{"coordinates":[[116,40],[116,40.002],[116.003,40.002]]},
            "legs":[{"steps":[{"mode":"cycling","name":"北街","maneuver":{"type":"depart","location":[116,40]}},
                {"mode":"pushing bike","maneuver":{"type":"turn","modifier":"right","location":[116,40.002]}}]}]},
            {"duration":143,"distance":475,"geometry":{"coordinates":[[116,40],[116.003,40.003]]}}]}""")
        val routes = Osrm.parseRoutes(response, start, end, RouteMode.BIKE)
        assertEquals(2, routes.size)
        assertSame(routes.last(), RoutePreference.SHORT.rank(routes).first())
        assertEquals(routes.first().minutes, routes.last().minutes)
        assertSame(routes.first(), RoutePreference.FAST.rank(routes.reversed()).first())
        val trip = Navigation(routes.first(), end, null, RoutePreference.FAST)
        assertTrue(trip.autoReplan)
        assertNull(trip.transit)
        val road = trip.road!!
        trip.update(start.point, 5f, 0)
        assertTrue(road.state.instruction.endsWith("骑行"))
        assertEquals("右转，请下车推行", road.state.action)
        val far = road.state.announcement
        trip.update(Point(40.0013, 116.0), 5f, 10000)
        assertNotEquals(far, road.state.announcement)
        trip.update(Point(40.002, 116.0), 5f, 20000)
        assertTrue(road.state.instruction.endsWith("下车推行"))
        trip.update(start.point, 5f, 30000)
        trip.update(start.point, 5f, 34000)
        assertEquals(RoadPhase.OFF_ROUTE, road.state.phase)
        assertFalse(trip.replaceRoad(Osrm.parse(response, start, end, RouteMode.WALK)))
        assertTrue(trip.replaceRoad(routes.first()))
        assertEquals(RoutePreference.FAST, trip.preference)
        trip.update(road.leg.path.last(), 5f, 40000)
        assertTrue(trip.finished)
    }

    @Test fun electricBikeStepsUseProviderGeometryAndDurationUnits() {
        val samples = mapOf(
            Provider.AMAP to """{"route":{"paths":[{"distance":"200","cost":{"duration":"120"},"steps":[
              {"polyline":"116,40;116,40.001","navi":{"action":"右转"}},
              {"polyline":"116,40.001;116.001,40.001","road_name":"东街"}]}]}}""",
            Provider.BAIDU to """{"result":{"routes":[{"distance":200,"duration":120,"steps":[
              {"path":"116,40;116,40.001","instructions":"骑行100米"},{"path":"116,40.001;116.001,40.001"}]}]}}""",
            Provider.TENCENT to """{"result":{"routes":[{"distance":200,"duration":2,"polyline":[40,116,1000,0,0,1000],
              "steps":[{"polyline_idx":[0,2],"act_desc":"右转"},{"polyline_idx":[2,4]}]}]}}"""
        )
        for ((provider, sample) in samples) {
            val plan = parseJourneys(provider, JSONObject(sample), RouteMode.EBIKE).single()
            val trip = Navigation(plan, end, provider)
            assertEquals(RouteMode.EBIKE, trip.mode)
            assertEquals(2, plan.minutes)
            val road = trip.road!!
            trip.update(road.leg.path.first(), 5f, 0)
            assertTrue(road.state.action.startsWith("右转"))
            assertNull(road.state.guide)
            assertFalse(trip.replaceRoad(parseJourneys(provider, JSONObject(sample), RouteMode.BIKE).single()))
        }
    }

    @Test fun androidRidePathUsesSharedVertices() {
        val a = LatLonPoint(40.0, 116.0)
        val b = LatLonPoint(40.001, 116.0)
        val c = LatLonPoint(40.001, 116.001)
        val ride = RidePath().apply {
            duration = 90
            steps = listOf(RideStep().apply { polyline = listOf(a, b); action = "右转" },
                RideStep().apply { polyline = listOf(b, c); instruction = "下车推行" })
        }.journey()!!
        assertEquals(RouteMode.BIKE, ride.mode)
        val leg = ride.legs.single()
        assertTrue(leg.steps.last().dismount)
        assertEquals(1, leg.steps.last().start)
        assertEquals("右转", leg.steps.last().turn)
    }
}
