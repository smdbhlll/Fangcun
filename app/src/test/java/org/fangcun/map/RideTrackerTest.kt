package org.fangcun.map

import org.junit.Assert.*
import org.junit.Test

class RideTrackerTest {
    private val stops = (0..4).map { Point(39.9 + 0.01 * it, 116.3) }
    private val rail = Leg(Mode.METRO, "1号线", "甲", "丙", stops = listOf("乙"), stopCount = 2, path = stops.take(3))
    private val bus = Leg(Mode.BUS, "2路", "丙", "戊", stops = listOf("丁"), stopCount = 2, path = stops.drop(2))

    @Test fun advanceRadiusAndManualCorrectionsArePerLine() {
        val plan = Journey(listOf(rail.copy(stationPoints = rail.path), bus.copy(stationPoints = bus.path)), 20, "测试")
        val tracker = RideTracker(plan, 2, 300)
        tracker.update(stops[0], 8f, 0)
        assertTrue(tracker.state.reminder.contains("两站"))
        tracker.update(stops[1], 8f, 1000)
        assertTrue(tracker.state.reminder.contains("下一站"))
        val near = Point(stops[2].lat - 0.002, stops[2].lon)
        tracker.update(near, 80f, 2000)
        assertFalse(tracker.state.closeToStop)
        tracker.update(near, 8f, 3000)
        assertTrue(tracker.state.closeToStop)
        tracker.confirm(2, 4000)
        assertFalse(tracker.state.closeToStop)
        tracker.step(true, 5000)
        tracker.update(null, 0f, 31000)
        assertEquals("上次确认", tracker.state.status)
        assertEquals("2路", tracker.state.line.leg.title)
    }

    @Test fun stopOrderSignalLossAndTransfer() {
        val legs = listOf(rail.copy(stationPoints = rail.path), Leg(Mode.WALK, "换乘"), bus.copy(stationPoints = bus.path))
        val trip = RideTracker(Journey(legs, 20, "离线换乘"))
        trip.update(stops[0], 6f, 0)
        trip.update(stops[1], 6f, 1000)
        assertEquals(1, trip.state.remaining)
        assertEquals(2, trip.state.remainingAfter)
        trip.update(stops[0], 5f, 1100)
        trip.update(stops[2], 230f, 1200)
        trip.update(null, 0f, 2000)
        assertEquals("乙", trip.state.station)
        assertEquals("上次确认", trip.state.status)
        trip.update(stops[2], 5f, 3000)
        assertTrue(trip.state.message.contains("换乘2路"))
        trip.update(stops[3], 5f, 5000)
        assertEquals("丁", trip.state.station)
        trip.update(stops[4], 5f, 6000)
        assertTrue(trip.state.finished)
    }

    @Test fun providerRoadShapeCannotTriggerStationAndManualCorrectionIsHeld() {
        val trip = RideTracker(Journey(listOf(rail, bus.copy(stationPoints = stops.drop(2))), 20, "高德"))
        trip.update(stops[1], 6f, 0)
        assertEquals(-1, trip.state.index)
        repeat(4) { trip.step(true, 1000) }
        assertEquals("丙", trip.state.station)
        trip.update(stops[4], 8f, 1500)
        assertEquals(0, trip.state.index)
        trip.update(stops[3], 8f, 26500)
        assertEquals("丁", trip.state.station)
    }

    @Test fun knownBoardingAndExitPositionsDoNotInventIntermediateStops() {
        val line = RideLine(rail.copy(stationPoints = listOf(stops[0], stops[2])))
        assertEquals(0, line.nearest(stops[0]))
        assertNull(line.nearest(stops[1]))
        assertEquals(2, line.nearest(stops[2]))
    }
}
