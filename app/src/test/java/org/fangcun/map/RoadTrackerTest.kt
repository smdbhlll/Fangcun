package org.fangcun.map

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RoadTrackerTest {
    private val start = Point(40.0, 116.0)
    private val corner = Point(40.001, 116.0)
    private val end = Point(40.001, 116.001)
    private val leg = Leg(Mode.WALK, "步行", path = listOf(start, corner, end), steps = listOf(
        RoadStep(0, "向北出发"), RoadStep(1, "向东步行")))

    @Test fun movingAlongSegmentsAdvancesTurnAndArrivalRequiresAccurateFix() {
        val road = RoadTracker(leg, "公园")
        road.update(Point(40.0005, 116.0), 5f, 1000)
        assertEquals("右转", road.state.action)
        assertEquals(56, road.state.untilAction)
        assertEquals(141, road.state.remaining)
        road.update(corner, 5f, 2000)
        assertEquals("向东步行", road.state.instruction)
        assertEquals(85, road.state.remaining)
        road.update(end, 150f, 3000)
        assertEquals(RoadPhase.WAITING, road.state.phase)
        road.update(end, 5f, 4000)
        assertEquals(RoadPhase.ARRIVED, road.state.phase)
    }

    @Test fun sustainedDeviationAndReturnToPath() {
        val road = RoadTracker(leg, "公园")
        road.update(start, 8f, 1000)
        val away = Point(40.0001, 116.0008)
        road.update(away, 8f, 2000)
        assertEquals(RoadPhase.MOVING, road.state.phase)
        road.update(away, 8f, 5500)
        assertEquals(RoadPhase.OFF_ROUTE, road.state.phase)
        road.update(corner, 8f, 6500)
        assertEquals(RoadPhase.MOVING, road.state.phase)
    }

    @Test fun destinationPinBeyondRoadEndpointIsNotOffRoute() {
        val pin = Point(40.0013, 116.001)
        val road = RoadTracker(leg, "公园", pin)
        road.update(end, 7f, 1000)
        assertEquals(RoadPhase.MOVING, road.state.phase)
        assertEquals(33, road.state.remaining)
        road.update(pin, 7f, 5000)
        assertEquals(RoadPhase.ARRIVED, road.state.phase)
    }

    @Test fun atTurnFollowOutgoingRoadWithoutRepeatingOriginalDistance() {
        val road = RoadTracker(leg.copy(steps = listOf(RoadStep(0, "向北"),
            RoadStep(1, "右转，沿新街步行85米", "右转", "新街"))), "公园")
        road.update(corner, 6f, 1000)
        assertEquals("沿新街向东走", road.state.instruction)
    }

    @Test fun firstAndLastMileStayInNavigation() {
        val station = Point(40.01, 116.001)
        val destination = Place("广场", Point(40.012, 116.001))
        val bus = Leg(Mode.BUS, "公交", "甲", "乙", stationPoints = listOf(end, station))
        val last = Leg(Mode.WALK, "步行", path = listOf(station, destination.point), straightLine = true)
        val trip = Navigation(Journey(listOf(leg, bus, last), 15, "离线换乘"), destination, null)
        assertEquals("甲", trip.road?.target)
        trip.update(end, 6f, 2000)
        assertNull(trip.road)
        trip.update(station, 6f, 4000)
        assertTrue(trip.hasFollowingWalk)
        assertFalse(trip.finished)
        trip.update(station, 6f, 15000)
        assertEquals("广场", trip.road?.target)
        trip.update(destination.point, 6f, 18000)
        assertTrue(trip.finished)
    }

    @Test fun providerStepOffsetsUsePathVertices() {
        val inputs = mapOf(
            Provider.AMAP to """{"route":{"paths":[{"steps":[
                {"instruction":"走到路口","action":"右转","polyline":"116,40;116,40.001"},
                {"instruction":"沿街步行","polyline":"116,40.001;116.001,40.001"}]}]}}""",
            Provider.BAIDU to """{"result":{"routes":[{"steps":[
                {"instruction":"走到路口","path":"116,40;116,40.001"},
                {"instruction":"沿街步行","path":"116,40.001;116.001,40.001"}]}]}}""",
            Provider.TENCENT to """{"result":{"routes":[{"polyline":[40,116,1000,0,0,1000],"steps":[
                {"instruction":"走到路口","polyline_idx":[0,2]},
                {"instruction":"沿街步行","polyline_idx":[2,4]}]}]}}"""
        )
        for ((provider, json) in inputs) {
            val road = parseJourneys(provider, JSONObject(json), RouteMode.WALK).single().legs.single()
            assertEquals(3, road.path.size)
            assertEquals(listOf(0, 1), road.steps.map { it.start })
            val tracker = RoadTracker(road, "终点")
            tracker.update(road.path.first(), 5f, 0)
            assertEquals("右转", tracker.state.action)
            tracker.update(road.path[1], 5f, 1000)
            assertEquals("沿街步行", tracker.state.instruction)
        }
    }
}
