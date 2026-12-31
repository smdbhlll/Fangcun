package org.fangcun.map

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TrafficTest {
    @Test fun providersMatchTrafficToTheOriginalTurnGeometry() {
        val plans = mapOf(
            Provider.AMAP to """{"route":{"paths":[{"steps":[{"polyline":"116,40;116,40.001"},
                {"polyline":"116,40.001;116.001,40.001","tmcs":[{"status":"拥堵","polyline":"116,40.001;116.001,40.001"}]}]}]}}""",
            Provider.BAIDU to """{"result":{"routes":[{"steps":[{"path":"116,40;116,40.001;116.001,40.001",
                "traffic_condition":[{"status":0,"geo_cnt":1},{"status":3,"geo_cnt":2}]}]}]}}""",
            Provider.TENCENT to """{"result":{"routes":[{"polyline":[40,116,1000,0,0,1000],"steps":[{"polyline_idx":[0,5]}],
                "speed":[{"level":3,"polyline_idx":[0,3]},{"level":2,"polyline_idx":[2,5]},{"level":4,"polyline_idx":[8,11]}]}]}}"""
        )
        for ((provider, sample) in plans) {
            val plan = parseJourneys(provider, JSONObject(sample), RouteMode.DRIVE).single()
            val leg = plan.legs.single()
            assertEquals(3, leg.path.size)
            val span = leg.traffic.single()
            assertEquals(Flow.BUSY, span.flow)
            assertEquals(1, span.start)
            assertEquals(2, span.end)
            assertTrue(span.meters in 82..89)
        }
    }

    @Test fun avoidCongestionRequiresLiveDrivingAndUsesTheProvidersPolicy() {
        val start = Place("甲", Point(40.0, 116.0))
        val end = Place("乙", Point(40.01, 116.02))
        val plan = Journey(listOf(Leg(Mode.DRIVE, "驾车", path = listOf(start.point, end.point))), 10, "测试")
        for ((provider, policy) in mapOf(Provider.AMAP to "strategy=12", Provider.BAIDU to "tactics=5",
            Provider.TENCENT to "policy=LEAST_TIME%2CREAL_TRAFFIC")) {
            val url = Online(provider, "test").routeUrl(start, end, "北京", RouteMode.DRIVE, RoutePreference.AVOID)
            assertTrue(url.query.contains(policy))
            assertTrue(Navigation(plan, end, provider, RoutePreference.AVOID).autoTraffic)
            assertFalse(Navigation(plan, end, provider).autoTraffic)
        }
        assertFalse(Navigation(plan, end, null, RoutePreference.AVOID).autoTraffic)
        val offline = Navigation(plan.copy(walkSource = WalkSource.LOCAL), end, Provider.AMAP, RoutePreference.AVOID)
        assertTrue(offline.autoReplan)
        assertFalse(offline.liveDriving)
        assertFalse(offline.autoTraffic)
    }

    @Test fun offlineParkingIsBoundedAndSupportsUnnamedLots() {
        val center = Point(39.91, 116.4)
        val results = localParking(File("src/main/assets/transit/parking.tsv").bufferedReader(), center)
        assertTrue(results.isNotEmpty())
        assertTrue(results.all { it.name.isNotBlank() && it.point.distanceTo(center) <= 3000 })
    }
}
