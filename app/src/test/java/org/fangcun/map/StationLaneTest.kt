package org.fangcun.map

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StationLaneTest {
    private val station = Place("广场", Point(40.0, 116.0))
    private val entrance = """{"type":"node","id":1,"lat":40,"lon":116,
        "tags":{"railway":"subway_entrance","name":"广场","ref":"A"}}"""
    private val steps = """{"id":20,"nodes":[1,2],"geometry":[{"lat":40,"lon":116},{"lat":40.0001,"lon":116}],
        "tags":{"highway":"steps","incline":"down"}}"""
    private val hall = """{"id":21,"nodes":[2,3],"geometry":[{"lat":40.0001,"lon":116},{"lat":40.0001,"lon":116.001}],
        "tags":{"highway":"corridor","level":"-1"}}"""
    private val escalator = """{"id":22,"nodes":[3,4],"geometry":[{"lat":40.0001,"lon":116.001},{"lat":40.0002,"lon":116.001}],
        "tags":{"highway":"steps","conveying":"forward","incline":"up"}}"""
    private fun data(vararg features: String) = JSONObject("""{"elements":[${features.joinToString(",")}]}""")

    @Test fun stationCombinesOnlyConnectedFacilitiesAndRespectsEscalatorDirection() {
        val map = StationWalks(station, emptyList(), data(entrance, steps, hall, escalator))
        val route = map.paths.single()
        assertEquals("A口", route.from)
        assertEquals(3, route.steps.size)
        assertTrue(route.steps[0].instruction.contains("下行楼梯"))
        assertTrue(route.steps[1].instruction.contains("楼层 -1"))
        assertTrue(route.steps[2].instruction.contains("上行自动扶梯"))
        val walk = WalkArea(station.point, 500, data(steps, hall, escalator))
        val end = Place("扶梯口", Point(40.0002, 116.001))
        assertThrows(IllegalArgumentException::class.java) { walk.route(end, station, false) }
    }

    @Test fun stationDoesNotInventAccessAcrossLevelsOrPrivatePassages() {
        for (corridor in listOf(hall.replace("[2,3]", "[8,3]"), hall.replace("\"level\"", "\"access\":\"private\",\"level\""))) {
            val map = StationWalks(station, emptyList(), data(entrance, steps, corridor, escalator))
            assertEquals(2, map.paths.size)
            assertTrue(map.paths.single { it.to == "A口" }.steps.single().instruction.contains("上行楼梯"))
        }
        assertTrue(StationWalks(station, emptyList(), data(entrance, hall)).paths.isEmpty())
    }

    private val street = """{"id":30,"geometry":[{"lat":40,"lon":116},{"lat":40.004,"lon":116}],
        "tags":{"highway":"primary","oneway":"yes","lanes":"3","width:lanes":"3.5|3.5|3.5"}}"""
    private val atlas = LaneAtlas(data(street))
    private val guide = LaneGuide(1, listOf(Lane("←", true), Lane("↑", false), Lane("→", false)))
    private val road = Leg(Mode.DRIVE, "路线", path = listOf(station.point, Point(40.004, 116.0)), laneGuides = listOf(guide))

    @Test fun rawLateralPositionNeedsStableFixesAndIsIndependentFromRecommendation() {
        val tracker = RoadTracker(road, "终点").apply { laneAtlas = atlas }
        val right = Point(40.001, 116.000041)
        tracker.update(right, 0.5f, 1000, 0f)
        assertNull(tracker.state.estimatedLane)
        tracker.update(right, 0.5f, 1500, 0f)
        tracker.update(right, 0.5f, 2000, 0f)
        assertEquals(3, tracker.state.estimatedLane)
        assertEquals(guide, tracker.state.guide)
        assertTrue(tracker.state.lanePrompt!!.contains("第1车道"))
        tracker.expireLane()
        assertNull(tracker.state.estimatedLane)
        tracker.update(right, 5f, 2500, 0f)
        assertNull(tracker.state.estimatedLane)
        tracker.update(right, 0.5f, 3000, 0f)
        assertNull(tracker.state.estimatedLane)
        tracker.update(null, 0.5f, 4000)
        assertNull(tracker.state.laneDiagram)
    }

    @Test fun ambiguousRoadsBoundariesAndWrongHeadingsHideLaneNumber() {
        val center = Point(40.001, 116.0)
        val match = atlas.match(center, 0.0, center)!!
        assertEquals(1, match.road.lane(-3.5, 0.5f))
        assertEquals(2, match.road.lane(0.0, 0.5f))
        assertNull(match.road.lane(-1.75, 0.1f))
        assertNull(match.road.lane(7.0, 0.1f))
        assertNull(atlas.match(center, 180.0, center))
        val ambiguous = LaneAtlas(data(street, street.replace("30,", "31,")))
        assertNull(ambiguous.match(center, 0.0, center))
        val position = LanePosition()
        for (time in 1L..4L) assertNull(position.update(match, 90f, 0.3f, time * 1000))
        val twoWay = LaneAtlas(data(street.replace("yes", "no")))
        assertNull(twoWay.match(center, 0.0, center))
    }
}
