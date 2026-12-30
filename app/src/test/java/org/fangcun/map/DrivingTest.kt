package org.fangcun.map

import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.route.DrivePath
import com.amap.api.services.route.DriveStep
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DrivingTest {
    private val start = Place("起点", Point(40.0, 116.0))
    private val end = Place("停车场", Point(40.004, 116.003))
    private val response = JSONObject("""{"routes":[{"distance":590,"duration":125,
        "geometry":{"coordinates":[[116,40],[116,40.002],[116,40.003],[116.003,40.003]]},
        "legs":[{"steps":[
            {"name":"甲街","maneuver":{"type":"depart","location":[116,40]},
             "intersections":[{"location":[116,40.002],"lanes":[
                {"valid":false,"indications":["left"]},{"valid":true,"indications":["straight","right"]},
                {"valid":false,"indications":["none"]}]}]},
            {"name":"乙街","maneuver":{"type":"turn","modifier":"right","location":[116,40.003]},
             "intersections":[{"location":[116,40.003],"bearings":[0,90,180]}]},
            {"maneuver":{"type":"arrive","location":[116.003,40.003]}}
        ]}]}]}""")
    private val route = Osrm.parse(response, start, end, RouteMode.DRIVE)

    @Test fun nearbyLaneDecisionsAdvanceAndDropOnPoorFixes() {
        val leg = route.legs.single()
        val second = LaneGuide(2, listOf(Lane("↑", true), Lane("→", false)))
        val tracker = RoadTracker(leg.copy(laneGuides = leg.laneGuides + second), end.name)
        tracker.update(start.point, 5f, 0)
        assertEquals("再行111 米，建议走从左数第1车道", tracker.state.followingAdvice)
        assertTrue(tracker.state.speech.contains(tracker.state.followingAdvice))
        tracker.update(start.point, 35f, 1000)
        assertNull(tracker.state.lanePrompt)
        assertEquals("", tracker.state.followingAdvice)
        tracker.update(Point(40.0022, 116.0), 5f, 12000)
        assertEquals(second, tracker.state.guide)
        assertEquals("", tracker.state.followingAdvice)
        tracker.update(Point(40.0022, 116.001), 5f, 13000)
        assertNull(tracker.state.guide)
    }

    @Test fun exitRampUsesSignAndLongerLookAheadOnlyForDriving() {
        val sample = JSONObject("""{"routes":[{"distance":1060,"duration":58,
            "geometry":{"coordinates":[[116,40],[116,40.008],[116.002,40.008]]},
            "legs":[{"steps":[{"maneuver":{"type":"depart","location":[116,40]}},
            {"exits":"12B","destinations":"机场;车站",
             "maneuver":{"type":"off ramp","modifier":"slight right","location":[116,40.008]},
             "intersections":[{"location":[116,40.008],"lanes":[
                {"valid":false,"indications":["straight"]},{"valid":true,"indications":["slight right"]}]}]}]}]}]}""")
        val leg = Osrm.parse(sample, start, end, RouteMode.DRIVE).legs.single()
        val road = RoadTracker(leg, end.name)
        road.update(start.point, 5f, 0)
        assertEquals(890, road.state.untilGuide)
        assertTrue(road.state.action.contains("经12B出口，往机场"))
        assertFalse(road.state.speech.contains("车道"))
        road.update(Point(40.004, 116.0), 5f, 20000)
        assertTrue(road.state.speech.contains("第2车道"))
        val normal = RoadTracker(leg.copy(steps = leg.steps.map { it.copy(exitRamp = false) }), end.name)
        normal.update(start.point, 5f, 0)
        assertNull(normal.state.guide)
        assertTrue(Osrm.parse(sample, start, end, RouteMode.BIKE).legs.single().laneGuides.isEmpty())
    }

    @Test fun movingCourseDisambiguatesOverlappingSegments() {
        val path = listOf(start.point, Point(40.01, 116.0), start.point)
        val leg = Leg(Mode.DRIVE, "往返", path = path)
        val plan = Journey(listOf(leg), 5, "测试")
        val midpoint = Point(40.005, 116.0)
        val inbound = Navigation(plan, start, null)
        inbound.update(midpoint, 5f, 1000, 180f)
        assertEquals(1, inbound.road!!.state.segment)
        val outbound = Navigation(plan, start, null)
        outbound.update(midpoint, 5f, 1000, 0f)
        assertEquals(0, outbound.road!!.state.segment)
    }

    @Test fun laneAdvicePassesBeforeTurnAndArrivalUsesDrivableEndpoint() {
        val trip = Navigation(route, end, null)
        val tracker = trip.road!!
        assertNull(trip.transit)
        trip.update(start.point, 5f, 0)
        val first = tracker.state
        assertEquals("右转，进入乙街", first.action)
        assertEquals(222, first.untilGuide)
        assertEquals(listOf("←", "↑→", "–"), first.guide!!.lanes.map { it.arrows })
        assertTrue(first.speech.contains("从左数第2车道"))
        trip.update(Point(40.0022, 116.0), 5f, 15000)
        assertNull(tracker.state.guide)
        assertNotEquals(first.announcement, tracker.state.announcement)
        assertEquals(first.action, tracker.state.action)
        trip.update(Point(40.003, 116.0), 5f, 20000)
        assertEquals("沿乙街向东行驶", tracker.state.instruction)
        trip.update(tracker.goal, 100f, 35000)
        assertFalse(trip.finished)
        trip.update(tracker.goal, 5f, 37000)
        assertTrue(trip.finished)
    }

    @Test fun junctionFollowsDrivingDirectionAndDisappearsAfterTurning() {
        val road = Navigation(route, end, null).road!!
        road.update(start.point, 5f, 0)
        assertNull(road.state.junction)
        road.update(Point(40.001, 116.0), 5f, 1000)
        assertEquals(90, road.state.junction?.turn)
        assertEquals(listOf(0, 90, 180), road.state.junction?.branches)
        road.update(Point(40.003, 116.001), 5f, 2000)
        assertNull(road.state.junction)
    }

    @Test fun uTurnAcrossMedianUsesManeuverInsteadOfFirstBend() {
        val leg = route.legs.single()
        val turn = leg.steps.last().copy(turn = "掉头")
        val road = RoadTracker(leg.copy(steps = listOf(leg.steps.first(), turn)), end.name)
        road.update(Point(40.001, 116.0), 5f, 1000)
        assertEquals(180, road.state.junction?.turn)
    }

    @Test fun sustainedDeviationCanOnlyReplaceWithADrivingRoute() {
        val trip = Navigation(route, end, null)
        val away = Point(40.001, 116.002)
        trip.update(start.point, 5f, 0)
        trip.update(away, 5f, 1000)
        assertEquals(RoadPhase.MOVING, trip.road!!.state.phase)
        trip.update(away, 5f, 4500)
        assertEquals(RoadPhase.OFF_ROUTE, trip.road!!.state.phase)
        assertFalse(trip.replaceRoad(Osrm.parse(response, start, end, RouteMode.WALK)))
        assertSame(route, trip.journey)
        val leg = Leg(Mode.DRIVE, "驾车", path = listOf(away, end.point))
        assertTrue(trip.replaceRoad(Journey(listOf(leg), 1, "新路线")))
        trip.update(away, 5f, 5000)
        assertEquals(RoadPhase.MOVING, trip.road!!.state.phase)
        assertNull(trip.road!!.state.guide)
    }

    @Test fun webProvidersUseDrivingGeometryAndTimeUnits() {
        val samples = mapOf(
            Provider.AMAP to """{"route":{"paths":[{"distance":200,"duration":120,"steps":[
              {"polyline":"116,40;116,40.001","action":"右转"},{"polyline":"116,40.001;116.001,40.001"}]}]}}""",
            Provider.BAIDU to """{"result":{"routes":[{"distance":200,"duration":120,"steps":[
              {"path":"116,40;116,40.001"},{"path":"116,40.001;116.001,40.001"}]}]}}""",
            Provider.TENCENT to """{"result":{"routes":[{"distance":200,"duration":2,"polyline":[40,116,1000,0,0,1000],
              "steps":[{"polyline_idx":[0,2],"act_desc":"右转"},{"polyline_idx":[2,4]}]}]}}"""
        )
        for ((provider, sample) in samples) {
            val plan = parseJourneys(provider, JSONObject(sample), RouteMode.DRIVE).single()
            assertTrue(plan.driving)
            assertEquals(2, plan.minutes)
            val road = Navigation(plan, end, provider).road!!
            assertEquals(3, road.leg.path.size)
            road.update(road.leg.path.first(), 5f, 1000)
            assertEquals("右转", road.state.action)
        }
    }

    @Test fun androidDriveStepsRetainActionsAcrossSharedVertices() {
        val a = LatLonPoint(40.0, 116.0)
        val b = LatLonPoint(40.001, 116.0)
        val c = LatLonPoint(40.001, 116.001)
        val path = DrivePath().apply {
            duration = 110
            steps = listOf(DriveStep().apply { polyline = listOf(a, b); action = "右转" },
                DriveStep().apply {
                    polyline = listOf(b, c)
                    road = "乙街"
                    setTMCs(listOf(com.amap.api.services.route.TMC().apply {
                        polyline = listOf(b, c)
                        status = "缓行"
                    }))
                })
        }
        val leg = path.journey()!!.legs.single()
        assertEquals(Mode.DRIVE, leg.mode)
        assertEquals(Flow.SLOW, leg.traffic.single().flow)
        assertEquals(1, leg.traffic.single().start)
        assertEquals(1, leg.steps.last().start)
        assertEquals("右转", leg.steps.last().turn)
    }
}
