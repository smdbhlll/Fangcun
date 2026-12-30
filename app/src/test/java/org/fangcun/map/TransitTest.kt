package org.fangcun.map

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TransitTest {
    private val transit = Transit(File("src/main/assets/transit/network.tsv").bufferedReader())
    private val beijing = transit.cities.first { it.name == "北京" }.point

    private fun station(name: String) = transit.search(name, beijing).first { it.name == name }

    @Test fun gateChoiceAndWalkingRefinementPreserveTransit() {
        val station = station("天安门东")
        val gates = transit.gatesAt(station.point)
        assertEquals(setOf("A口", "B口"), gates.map { it.name }.toSet())
        val end = Place("广场", Point(39.907, 116.3932))
        val nearby = Point(39.90583, 116.369918).myLocation()
        val plan = transit.routes(nearby, end).first { it.legs.any { l -> l.to == station.name } }
        assertEquals(Mode.METRO, plan.legs.first().mode)
        val walk = plan.legs.last()
        assertEquals("A口", walk.exit?.name)
        val updated = plan.withWalk(plan.legs.lastIndex, Leg(Mode.WALK, "步行", meters = 160, minutes = 3,
            path = listOf(walk.walkStart, end.point), steps = listOf(RoadStep(0, "向西走"))))
        assertSame(plan.legs.first(), updated.legs.first())
        assertEquals(walk.exit, updated.legs.last().exit)
        assertFalse(updated.legs.last().straightLine)
        assertTrue(updated.walkingMeters >= 160)
        assertEquals(updated.minutes * 60, updated.durationSeconds)
        assertTrue(transit.stations.any { it.city == "广州" && it.detail.startsWith("公交") })
    }

    @Test fun preferDirectOrShorterWalkBeforeLimitingAlternatives() {
        val network = Transit(listOf(
            "C\t城市\t0\t0",
            "M\t起点\t0\t0\t甲线", "M\t远站\t0\t800\t直达线",
            "M\t中转\t0\t5000\t甲线", "M\t终点\t0\t10000\t乙线",
            "L\t直达线\t112233\t\t1,3", "L\t甲线\t112233\t\t0,2", "L\t乙线\t112233\t\t2,3"
        ).joinToString("\n").reader().buffered())
        val start = network.stations.first()
        val end = network.stations.last()
        val direct = network.routes(start, end, RoutePreference.FEWER_TRANSFERS).first()
        val walk = network.routes(start, end, RoutePreference.LESS_WALK).first()
        assertEquals(0, direct.transfers)
        assertEquals(1, walk.transfers)
        assertTrue(direct.walkingMeters > walk.walkingMeters)
    }

    @Test fun changeTrainsThenWalkToTheBus() {
        val start = transit.search("北京西站", beijing).first { it.name == "北京西站" && it.detail.startsWith("地铁") }
        val end = station("北京体育大学")
        val plans = transit.routes(start, end)
        val plan = plans.first { it.legs.map { leg -> leg.mode } == listOf(Mode.METRO, Mode.METRO, Mode.WALK, Mode.BUS) }
        assertEquals(listOf("9号线", "4号线", "365路"), plan.legs.filter { it.mode != Mode.WALK }.map { it.title })
        assertEquals(2, plan.transfers)
        assertTrue(plan.walkingMeters > 0)
        assertTrue(plan.legs.zipWithNext().all { (a, b) -> a.path.last() == b.path.first() })
        assertTrue(plan.legs.filter { it.mode != Mode.WALK }.all { it.stops.size + 1 == it.stopCount })
    }

    @Test fun crossNominalRingTerminusWithoutTransferring() {
        fun metro(name: String) = transit.search(name, beijing).first { it.name == name && it.detail.startsWith("地铁") }
        val trip = transit.routes(metro("车公庄"), metro("积水潭")).first()
        val train = trip.legs.single()
        assertEquals("2号线", train.title)
        assertEquals(listOf("西直门"), train.stops)
        assertTrue(train.direction.startsWith("内环"))
        assertTrue(transit.routes(station("车公庄"), station("上海火车站")).isEmpty())
    }
}
