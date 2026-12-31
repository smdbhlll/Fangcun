package org.fangcun.map

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MapNavigationTest {
    private val start = Place("西门", Point(40.0, 116.0))
    private val end = Place("东门", Point(40.0, 116.002))

    @Test fun coordinateLinksUseTheSpecifiedDatum() {
        val point = start.point
        val gcj = Coords.toGcj(point)
        val bd = Coords.mapToSdk(Coords.project(point, Provider.BAIDU), Provider.BAIDU)
        for (link in listOf(
            "geo:0,0?q=40,116(西门)",
            "（https://www.openstreetmap.org/#map=18/40/116）",
            "https://apis.map.qq.com/uri/v1/routeplan?to=西门&tocoord=40%2C116&coord_type=1",
            "https://api.map.baidu.com/direction?destination=latlng:40,116|name:西门&coord_type=wgs84",
            "来自分享 https://www.openstreetmap.org/?mlat=40&mlon=116#map=16/40/116",
            "https://uri.amap.com/marker?position=${gcj.lon}%2C${gcj.lat}&name=西门",
            "https://apis.map.qq.com/uri/v1/marker?marker=coord:${gcj.coords()};title:西门",
            "https://api.map.baidu.com/marker?location=${bd.coords()}&title=西门",
            "https://api.map.baidu.com/direction?destination=latlng%3A40%2C116%7Cname%3A西门&coord_type=wgs84"
        )) assertEquals(link, 0, sharedPlace(link)!!.point.distanceTo(point))
        assertNull(sharedPlace("https://uri.amap.com.example.org/marker?position=116,40"))
        assertNull(sharedPlace("geo:90,300"))
        assertNull(sharedPlace("geo:0,0?q=西门"))
    }

    @Test fun directNavigationFollowsTheFixAndLatchesOneAccurateRadiusEntry() {
        val trip = Navigation(directWalk(start, end), end, Provider.AMAP, destinationRadius = 100)
        assertFalse(trip.autoReplan)
        trip.update(start.point, 5f, 0)
        assertTrue(trip.road!!.state.prompt.contains("向东"))
        trip.update(Point(40.0005, 116.002), 80f, 1000)
        assertFalse(trip.radiusReached)
        trip.update(Point(40.0005, 116.002), 5f, 2000)
        assertTrue(trip.radiusReached)
        assertTrue(trip.road!!.state.prompt.contains("向南"))
        assertFalse(trip.finished)
        trip.update(start.point, 5f, 3000)
        assertTrue(trip.radiusReached)
        trip.update(end.point, 5f, 4000)
        assertTrue(trip.finished)
    }

    private fun area(vararg ways: String) = WalkArea(start.point, 500,
        JSONObject("""{"elements":[${ways.joinToString(",")}]}"""))

    private val crossing = """{"nodes":[1,2],"geometry":[{"lat":40,"lon":116},{"lat":40,"lon":116.002}],
        "tags":{"highway":"footway","oneway:foot":"yes"}}"""

    @Test fun aWalkingDownloadCannotSubstituteForACityVehicleNetwork() {
        val roads = OfflineRoads(null, area(crossing))
        val walk = roads.route(start, end, RouteMode.WALK, RoutePreference.SHORT, false)
        assertEquals(WalkSource.LOCAL, walk.walkSource)
        for (mode in listOf(RouteMode.DRIVE, RouteMode.BIKE)) {
            assertThrows(IllegalArgumentException::class.java) {
                roads.route(start, end, mode, RoutePreference.SHORT, false)
            }
        }
    }

    @Test fun projectedEndpointsOnOneEdgeRespectPedestrianDirection() {
        val graph = area(crossing)
        val a = Place("甲", Point(40.0, 116.0004))
        val b = Place("乙", Point(40.0, 116.0014))
        val route = graph.route(a, b, false)
        assertEquals(a.point.distanceTo(b.point), route.walkingMeters)
        assertTrue(Navigation(route, b, null).autoReplan)
        assertThrows(IllegalArgumentException::class.java) { graph.route(b, a, false) }
        assertThrows(IllegalArgumentException::class.java) { graph.route(start, Place("远处", Point(41.0, 116.0)), false) }
    }

    @Test fun localAccessWalkDoesNotReplanOrCountTheGapTwice() {
        val entrance = Place("入口", Point(40.0004, 116.0))
        val route = area(crossing).route(entrance, end, false)
        val trip = Navigation(route, end, null)
        trip.update(entrance.point, 5f, 0)
        trip.update(entrance.point, 5f, 4000)
        assertEquals(RoadPhase.MOVING, trip.road!!.state.phase)
        assertTrue(trip.road!!.state.prompt.contains("靠近步道"))
        val connector = directWalk(entrance, end).withWalk(0, route.legs.single())
        assertEquals(route.walkingMeters, connector.walkingMeters)
        trip.update(start.point, 5f, 5000)
        trip.update(end.point, 5f, 10000)
        assertTrue(trip.finished)
    }

    @Test fun localRoutesExcludeRestrictedRoads() {
        for (tag in listOf("foot" to "no", "access" to "private", "motorroad" to "yes", "sidewalk" to "no")) {
            val way = crossing.replace("oneway:foot", tag.first).replace("yes", tag.second)
            assertThrows(IllegalArgumentException::class.java) { area(way) }
        }
    }

    @Test fun crossingWaysWithoutSharedNodesDoNotConnect() {
        val bridge = """{"nodes":[3,4],"geometry":[{"lat":39.999,"lon":116.001},{"lat":40.001,"lon":116.001}],
            "tags":{"highway":"path"}}"""
        val graph = area(crossing, bridge)
        assertThrows(IllegalArgumentException::class.java) {
            graph.route(start, Place("北门", Point(40.001, 116.001)), false)
        }
    }

    @Test fun avoidingStepsChoosesAnActualDetour() {
        val bypass = """{"nodes":[1,3,2],"geometry":[{"lat":40,"lon":116},{"lat":40.001,"lon":116.001},
            {"lat":40,"lon":116.002}],"tags":{"highway":"residential","name":"环路"}}"""
        val graph = area(crossing.replace("footway", "steps"), bypass)
        val direct = graph.route(start, end, false)
        val detour = graph.route(start, end, true)
        assertTrue(detour.walkingMeters > direct.walkingMeters)
        assertTrue(detour.legs.single().instructions.any { "右转" in it })
        assertTrue(detour.avoidSteps)
    }
}
