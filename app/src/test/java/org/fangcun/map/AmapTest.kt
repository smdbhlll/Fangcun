package org.fangcun.map

import com.amap.api.services.busline.BusStationItem
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.route.BusPath
import com.amap.api.services.route.BusStep
import com.amap.api.services.route.RouteBusLineItem
import com.amap.api.services.route.WalkPath
import com.amap.api.services.route.WalkStep as SdkStep
import org.junit.Assert.*
import org.junit.Test

class AmapTest {
    private val center = Point(39.90861, 116.39993)
    private val start = LatLonPoint(39.9, 116.4)
    private val mid = LatLonPoint(39.902, 116.402)
    private val end = LatLonPoint(39.903, 116.404)

    @Test fun projectedAxesMatchCameraWithHeadingAndPanelOffset() {
        for (angle in listOf(0f, 65f, 180f, 290f)) {
            val frame = MapFrame(center, 15.8, 1080, 2400, 644f, 730f, 3f, angle, Provider.AMAP)
            val right = Coords.toGcj(frame.point(1040f, 1200f))
            val measured = frame.fromSdkAxis(frame.screenCenter, right, 500)!!
            assertEquals(frame.zoom, measured.zoom, 0.0001)
            assertEquals(644f, measured.x(center), 0.01f)
            assertEquals(730f, measured.y(center), 0.01f)
            assertEquals(frame.point(256f, 440f).lat, measured.point(256f, 440f).lat, 1e-7)
            assertNull(frame.fromSdkAxis(right, right, 500))
        }
    }

    @Test fun nativeGesturesAndAppCameraAgreeAcrossProviders() {
        for (provider in Provider.entries) {
            val frame = MapFrame(center, 16.4, 1080, 2400, 700f, 950f, 2.625f, 314f, provider)
            val native = Coords.mapToSdk(frame.screenCenter, provider)
            val mid = Coords.sdkToMap(native, provider)
            val right = Coords.project(frame.point(1040f, 1200f), provider)
            val measured = frame.fromSdkAxis(mid, right, 500)!!
            val callback = frame.fromSdkCamera(mid, frame.zoom, frame.bearing)
            for (actual in listOf(measured, callback)) {
                assertEquals(700f, actual.x(center), 0.05f)
                assertEquals(950f, actual.y(center), 0.05f)
                assertEquals(center.lon, actual.point(700f, 950f).lon, 1e-7)
            }
        }
    }

    @Test fun countryPreviewKeepsRouteCenteredWhenSdkStopsZoomingOut() {
        val midpoint = Point(41.9, 102.0)
        val stops = listOf(Point(39.91, 116.4), midpoint, Point(43.82559, 87.61688))
        for (provider in Provider.entries) {
            for (angle in listOf(0f, 64f, 270f)) {
                fun camera(level: Double) = MapFrame(midpoint, level, 1080, 2400, 655f, 835f, 3f, angle, provider)
                val expected = camera(4.0)
                for (requested in listOf(3.8, 3.0)) {
                    val frame = camera(requested)
                    val target = Coords.mapToSdk(frame.screenCenterAt(4.0), provider)
                    val actual = frame.fromSdkCamera(Coords.sdkToMap(target, provider), 4.0, angle)
                    for (point in stops) {
                        assertEquals(expected.x(point), actual.x(point), 0.01f)
                        assertEquals(expected.y(point), actual.y(point), 0.01f)
                    }
                }
            }
        }
    }

    @Test fun walkingKeepsTurnsAndRemovesSharedEndpoints() {
        val path = WalkPath().apply {
            duration = 80
            steps = listOf(
                SdkStep().apply { polyline = listOf(start, mid); action = "右转" },
                SdkStep().apply { polyline = listOf(mid, end); instruction = "沿路直行" }
            )
        }
        val walk = path.leg()!!
        assertEquals(3, walk.path.size)
        assertEquals(2, walk.minutes)
        assertEquals(1, walk.steps.last().start)
        assertEquals("右转", walk.steps.last().turn)
        assertEquals(116.402, Coords.toGcj(walk.path[1]).lon, 1e-6)
    }

    @Test fun transitKeepsIntermediateStationCoordinatesForNavigation() {
        fun station(label: String, point: LatLonPoint) = BusStationItem().apply {
            busStationName = label
            latLonPoint = point
        }
        val line = RouteBusLineItem().apply {
            busLineName = "地铁1号线(甲--丙)"
            departureBusStation = station("甲", start)
            passStations = listOf(station("乙", mid))
            arrivalBusStation = station("丙", end)
        }
        val path = BusPath().apply {
            steps = listOf(BusStep().apply { busLines = listOf(line) })
        }
        val ride = path.journey()!!.legs.single()
        assertEquals(Mode.METRO, ride.mode)
        assertEquals("丙", ride.direction)
        assertEquals(listOf("乙"), ride.stops)
        assertEquals(2, ride.stopCount)
        assertEquals(3, ride.stationPoints.size)
        assertEquals(ride.stationPoints, ride.path)
    }
}
