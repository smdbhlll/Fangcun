package org.fangcun.map

import android.location.GnssStatus.CONSTELLATION_BEIDOU
import android.location.GnssStatus.CONSTELLATION_GPS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionTest {
    @Test fun xiaomiProfileRequiresTheProMaxModel() {
        assertTrue(isXiaomi17ProMax("Xiaomi", "2509FPN0BC"))
        assertTrue(isXiaomi17ProMax("XIAOMI", "Xiaomi 17 Pro Max"))
        assertFalse(isXiaomi17ProMax("Xiaomi", "Xiaomi 17 Pro"))
        assertFalse(isXiaomi17ProMax("Other", "17 Pro Max"))
        assertTrue(acceptFix("gps", 5f, "gps", 5f, 450, fast = true))
        assertFalse(acceptFix("gps", 5f, "gps", 5f, 450))
    }

    @Test fun priorityRequiresRecentParticipationAndComparableAccuracy() {
        assertFalse(recentBeiDou(0, 100, 50))
        assertFalse(recentBeiDou(3, 3000, 50))
        assertFalse(recentBeiDou(4, 50, 3000))
        assertTrue(recentBeiDou(1, 1000, 100))
        assertFalse(acceptFix("fused", 5f, "gps", 6f, 50))
        assertTrue(acceptFix("fused", 5f, "gps", 6f, 50, beiDou = true))
        assertFalse(acceptFix("gps", 6f, "fused", 5f, 1000, beiDou = true))
        assertTrue(acceptFix("gps", 6f, "fused", 5f, 1600, beiDou = true))
        assertTrue(acceptFix("gps", 6f, "fused", 2f, 200, beiDou = true))
        assertFalse(acceptFix("fused", 5f, "gps", 18f, 100, beiDou = true))
    }

    @Test fun onlyUsedBeiDouFrequenciesCountBeforeMergingSatellites() {
        val report = SatelliteReport(listOf(
            Satellite(CONSTELLATION_BEIDOU, 7, 26f, true, 1561098000f),
            Satellite(CONSTELLATION_BEIDOU, 7, 33f, true, 1176450000f),
            Satellite(CONSTELLATION_BEIDOU, 7, 38f, false, 1575420000f),
            Satellite(CONSTELLATION_GPS, 7, 42f, true, 1575420000f)
        ))
        assertEquals(1, report.beidouUsed)
        assertEquals(setOf("B1I", "B2a"), report.usedBands.toSet())
    }

    @Test fun isolatedJumpIsHeldUntilConfirmed() {
        val filter = JumpFilter()
        val origin = Point(40.0, 116.0)
        val spike = Point(40.01, 116.0)
        assertFalse(filter.accept(origin, 4f, spike, 6f, 500, 1500))
        assertTrue(filter.accept(origin, 4f, Point(40.0002, 116.0), 4f, 1000, 2000))
        assertFalse(filter.accept(origin, 4f, spike, 6f, 500, 2500))
        assertTrue(filter.accept(origin, 4f, spike, 6f, 1000, 3000))
    }

    @Test fun satelliteFixSurvivesOutOfOrderAndCoarserUpdates() {
        assertTrue(acceptFix("network", 30f, "gps", 12f, -450))
        assertFalse(acceptFix("network", 30f, "gps", 12f, -6000))
        assertTrue(acceptFix("fused", 12f, "gps", 12f, 0))
        assertFalse(acceptFix("gps", 12f, "fused", 30f, 1100))
        assertTrue(acceptFix("gps", 12f, "fused", 6f, 1100))
        assertTrue(acceptFix("gps", 12f, "gps", 14f, 1000))
        assertTrue(acceptFix("gps", 12f, "network", 30f, 11000))
    }

    @Test fun multipleBandsCountOnceWithoutDroppingUsedFlag() {
        val report = SatelliteReport(listOf(
            Satellite(CONSTELLATION_GPS, 9, 35f, true),
            Satellite(CONSTELLATION_BEIDOU, 9, 21f, true),
            Satellite(CONSTELLATION_BEIDOU, 9, 32f, false),
            Satellite(CONSTELLATION_BEIDOU, 12, 15f, false)
        ))
        assertEquals(3, report.signals.size)
        assertEquals(2, report.used)
        assertEquals(2, report.beidou)
        assertEquals(1, report.beidouUsed)
        assertEquals(Satellite(CONSTELLATION_BEIDOU, 9, 32f, true), report.signals.first())
    }

    @Test fun satelliteSignalsPrioritizeUsedAndStrongerBeiDou() {
        val report = SatelliteReport(listOf(
            Satellite(CONSTELLATION_BEIDOU, 1, 0f, false),
            Satellite(CONSTELLATION_GPS, 14, 40f, true),
            Satellite(CONSTELLATION_BEIDOU, 21, 31f, true),
            Satellite(CONSTELLATION_BEIDOU, 38, 45f, true),
            Satellite(CONSTELLATION_BEIDOU, 5, 22f, false)
        ))
        assertEquals(listOf(38, 21, 14, 5, 1), report.signals.map { it.id })
    }
}
