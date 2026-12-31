package org.fangcun.map

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class CityRouterTest {
    private val a = Place("西南", Point(40.002, 116.002))
    private val b = Place("东南", Point(40.002, 116.0035))
    private val c = Place("东北", Point(40.003, 116.0035))
    private val d = Place("西北", Point(40.003, 116.002))
    private val first = Place("甲", Point(40.002, 116.0024))
    private val second = Place("乙", Point(40.002, 116.0031))

    private class Street(val from: Place, val to: Place, val name: String,
                         val car: Int = 40, val oneWay: Boolean = false, val stairs: Boolean = false)
    private class Arc(val from: Place, val to: Place, val street: Street)

    // A single 0.01 degree grid cell. Exercise the production adjacency, name and turn readers.
    private fun city(vararg roads: Street, noCarTurn: List<Place> = emptyList()): CityGraph {
        val nodes = roads.flatMap { listOf(it.from, it.to) }.distinct()
        val arcs = roads.flatMap { listOf(Arc(it.from, it.to, it), Arc(it.to, it.from, it)) }
            .sortedBy { nodes.indexOf(it.from) }
        fun edge(from: Place, to: Place) = arcs.indexOfFirst { it.from == from && it.to == to }
        val data = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        fun write(vararg fields: Int) = fields.forEach { data.putInt(it) }
        val turns = if (noCarTurn.isEmpty()) 0 else 1
        write(0x314d4346, nodes.size, arcs.size, turns, 4000, 11600, 1, 1)
        write(0, nodes.size)
        for (place in nodes) {
            write((place.point.lat * 1e7).roundToInt(), (place.point.lon * 1e7).roundToInt(),
                arcs.indexOfFirst { it.from == place })
        }
        write(0, 0, arcs.size)
        var offset = 0
        for (arc in arcs) {
            val road = arc.street
            val car = if (road.oneWay && arc.from != road.from) 0 else road.car
            val flags = if (road.stairs) 0x0d030000 else 0x04050f00 + car
            write(nodes.indexOf(arc.to), edge(arc.to, arc.from), offset, flags)
            offset += road.name.encodeToByteArray().size + 1
        }
        if (turns > 0) {
            val (from, via, to) = noCarTurn
            write(edge(from, via), edge(via, to), 1)
        }
        arcs.forEach { data.put(it.street.name.encodeToByteArray()).put(0) }
        data.flip()
        return CityGraph("测试市", data)
    }

    @Test fun partialEdgesRespectDirectionForEachMode() {
        val map = city(Street(a, b, "单行街", oneWay = true))
        val drive = map.route(first, second, RouteMode.DRIVE, RoutePreference.DEFAULT, false)
        assertEquals(first.point.distanceTo(second.point), drive.legs.single().meters)
        assertEquals(WalkSource.LOCAL, drive.walkSource)
        assertNull(drive.legs.single().accessEnd)
        assertThrows(IllegalArgumentException::class.java) {
            map.route(second, first, RouteMode.DRIVE, RoutePreference.DEFAULT, false)
        }
        val cycling = map.route(second, first, RouteMode.BIKE, RoutePreference.SHORT, false)
        assertEquals(Mode.BIKE, cycling.legs.single().mode)
        assertEquals(first.point, cycling.legs.single().path.last())
        assertTrue(cycling.durationSeconds > drive.durationSeconds)
    }

    @Test fun reverseTripOnOneWaySegmentCanLoopAroundTheBlock() {
        val map = city(Street(a, b, "南街", oneWay = true), Street(b, c, "东街"),
            Street(c, d, "北街"), Street(d, a, "西街"))
        val route = map.route(second, first, RouteMode.DRIVE, RoutePreference.DEFAULT, false)
        assertEquals(listOf(second.point, b.point, c.point, d.point, a.point, first.point), route.legs.single().path)
        val trip = Navigation(route, first, null)
        trip.update(second.point, 3f, 0L)
        assertEquals("左转，进入东街", trip.road!!.state.action)
        assertTrue(trip.autoReplan)
    }

    @Test fun forbiddenLastTurnCanRequireReachingTheSameJunctionFromAnotherStreet() {
        val map = city(Street(a, b, "南街"), Street(a, d, "西街"), Street(d, b, "斜街"),
            Street(b, c, "东街"), noCarTurn = listOf(a, b, c))
        val stop = Place("门口", Point(40.0025, 116.0035))
        val drive = map.route(a, stop, RouteMode.DRIVE, RoutePreference.SHORT, false)
        assertEquals(listOf(a.point, d.point, b.point, stop.point), drive.legs.single().path)
        val bike = map.route(a, stop, RouteMode.BIKE, RoutePreference.SHORT, false)
        assertEquals(listOf(a.point, b.point, stop.point), bike.legs.single().path)
    }

    @Test fun fastestPathCanBeLongerThanShortestPath() {
        val map = city(Street(a, b, "巷道", car = 8), Street(a, d, "西街"),
            Street(d, c, "北街"), Street(c, b, "东街"))
        val short = map.route(a, b, RouteMode.DRIVE, RoutePreference.SHORT, false)
        val fast = map.route(a, b, RouteMode.DRIVE, RoutePreference.FAST, false)
        assertTrue(fast.legs.single().meters > short.legs.single().meters)
        assertTrue(fast.durationSeconds < short.durationSeconds)
    }

    @Test fun longTripsSkipIsolatedRoadsAndCheckTheDestinationBackwards() {
        val points = (1..9).map { Place(it.toString(), Point(40 + it / 1000.0, 116 + it / 1000.0)) }
        val street = points.zipWithNext { start, end -> Street(start, end, "单行街", oneWay = true) }
        val gate = Place("院门", Point(40.0093, 116.0093))
        val yard = Place("院内", Point(40.0095, 116.0085))
        val map = city(*street.toTypedArray(), Street(gate, yard, "内街"))
        val long = map.route(points.first(), gate, RouteMode.DRIVE, RoutePreference.SHORT, false)
        assertEquals(points.map { it.point }, long.legs.single().path)
        val short = map.route(gate, yard, RouteMode.DRIVE, RoutePreference.SHORT, false)
        assertEquals("内街", short.legs.single().steps.single().road)
    }

    @Test fun walkingIncludesAccessGapsAndCanAvoidStairs() {
        val map = city(Street(a, b, "", stairs = true), Street(a, d, "西街"),
            Street(d, c, "北街"), Street(c, b, "东街"))
        val gate = Place("门口", Point(40.0017, 116.002))
        val walk = map.route(gate, b, RouteMode.WALK, RoutePreference.SHORT, false)
        val detour = map.route(gate, b, RouteMode.WALK, RoutePreference.SHORT, true)
        assertEquals(gate.point.distanceTo(a.point) + a.point.distanceTo(b.point), walk.walkingMeters)
        assertEquals(gate.point, walk.legs.single().accessStart)
        assertEquals(b.point, walk.legs.single().accessEnd)
        assertEquals("楼梯", walk.legs.single().steps.first().road)
        assertTrue(detour.walkingMeters > walk.walkingMeters)
        assertTrue(detour.avoidSteps)
    }
}
