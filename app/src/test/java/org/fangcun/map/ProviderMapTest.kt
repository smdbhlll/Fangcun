package org.fangcun.map

import java.net.URLDecoder
import org.junit.Assert.*
import org.junit.Test

class ProviderMapTest {
    private val center = Point(39.90861, 116.39993)
    private fun view(provider: Provider, at: Point = center, angle: Float = 0f, zoom: Double = 16.0) =
        MapFrame(at, zoom, 720, 1520, 360f, 499f, 2f, angle, provider)

    @Test fun officialUrlsUseExistingKeysAndCorrectAxisOrder() {
        val gcj = Coords.toGcj(center)
        val xy = gcj.coords().split(',').reversed().joinToString(",")
        for (p in Provider.entries) {
            val window = MapWindow(p, center, 15, 500, 720)
            val url = Online(p, "sample+value").mapUrl(window)
            val params = URLDecoder.decode(url.query, "UTF-8").split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals("https", url.protocol)
            assertEquals("sample+value", params[if (p == Provider.BAIDU) "ak" else "key"])
            assertEquals("15", params["zoom"])
            when (p) {
                Provider.AMAP -> {
                    assertEquals("restapi.amap.com/v3/staticmap", url.host + url.path)
                    assertEquals(xy, params["location"])
                    assertEquals("500*720", params["size"])
                }
                Provider.BAIDU -> {
                    assertEquals("api.map.baidu.com/staticimage/v2", url.host + url.path)
                    assertEquals("gcj02ll", params["coordtype"])
                    assertEquals(xy, params["center"])
                    assertEquals("500", params["width"])
                    assertEquals("720", params["height"])
                }
                Provider.TENCENT -> {
                    assertEquals("apis.map.qq.com/ws/staticmap/v2/", url.host + url.path)
                    assertEquals(gcj.coords(), params["center"])
                    assertEquals("500*720", params["size"])
                }
            }
        }
    }

    @Test fun pickingAndProjectionShareCoordinatesWithRotatedProviderCamera() {
        for (p in Provider.entries) {
            val camera = view(p, angle = 67f)
            val place = Point(39.9101, 116.40122)
            val picked = camera.point(camera.x(place), camera.y(place))
            assertEquals(place.lat, picked.lat, 1e-7)
            assertEquals(place.lon, picked.lon, 1e-7)
            assertEquals(360f, camera.x(center), 0.01f)
            assertEquals(499f, camera.y(center), 0.01f)
            val window = MapWindow.forView(p, camera)
            assertTrue(window.covers(camera))
            assertFalse(window.covers(view(p, Point(31.23, 121.47))))
            assertFalse(window.covers(view(p, zoom = 11.0)))
        }
    }

    @Test fun highDensityRequestsPreserveCoverageAndUseEachProvidersScale() {
        for (p in Provider.entries) {
            val frame = MapFrame(center, 16.0, 1080, 2400, 540f, 1200f, 3f, provider = p)
            val window = MapWindow.forView(p, frame)
            val query = Online(p, "example").mapUrl(window).query.split('&')
            assertEquals(2, window.scale)
            assertTrue(window.covers(frame))
            assertTrue(window.acceptsImage(window.width * 2, window.height * 2))
            assertFalse(window.acceptsImage(window.width * 2, window.height))
            assertFalse(window.copy(scale = 1).covers(frame))
            if (p == Provider.BAIDU) {
                assertTrue("scaler=2" in query)
                assertTrue("zoom=17" in query)
                assertTrue(window.height <= 512)
            } else {
                assertTrue("scale=2" in query)
                assertTrue("zoom=16" in query)
            }
            assertEquals(1, MapWindow.forView(p, view(p, zoom = 19.0)).scale)
        }
    }

    @Test fun builtInTilesUsePhysicalPixelsWithinZoomAndMemoryLimits() {
        fun level(density: Float, zoom: Double, width: Int = 1080, height: Int = 2400) =
            MapFrame(center, zoom, width, height, width / 2f, height / 2f, density).streetLevel()
        assertEquals(16, level(1f, 16.0))
        assertEquals(17, level(3f, 16.0))
        assertEquals(19, level(3f, 19.0))
        assertTrue(level(2f, 16.0, 3200, 2400) < 17)
    }

    @Test fun windowsRespectProviderLimitsAndAllowSmallLocationUpdates() {
        for (p in Provider.entries) {
            val floor = MapWindow.minimumZoom(p, 720, 1520, 2f)
            for (zoom in listOf(floor, 12.5, 16.0, 17.5, 19.0)) {
                val frame = view(p, zoom = zoom)
                val window = MapWindow.forView(p, frame)
                val max = when (p) {
                    Provider.AMAP -> 1024
                    Provider.BAIDU -> 1024 / window.scale
                    Provider.TENCENT -> if (window.scale == 2) 900 else 1200
                }
                assertTrue(window.width in 64..max && window.height in 64..max)
                assertTrue(window.covers(frame))
                assertTrue(window.covers(view(p, center.copy(lat = center.lat + 0.00001), zoom = zoom)))
                assertTrue(when (p) {
                    Provider.AMAP -> window.level in 1..17
                    Provider.BAIDU -> window.level in 3..19
                    Provider.TENCENT -> window.level in 4..18
                })
            }
        }
    }
}
