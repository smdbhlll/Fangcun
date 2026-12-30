package org.fangcun.map

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class OnlineTest {
    @Test fun noRouteAndAuthenticationFailureAreDistinctAndDoNotEchoQuery() {
        val client = Online(Provider.AMAP, "")
        val noRoute = client.parseResponse("""{"status":"0","infocode":"20802"}""")
        assertTrue(parseJourneys(Provider.AMAP, noRoute, RouteMode.TRANSIT).isEmpty())
        val error = assertThrows(IOException::class.java) {
            client.parseResponse("""{"status":"0","infocode":"10001","info":"?key=example"}""")
        }
        assertTrue(error.message.orEmpty().contains("10001"))
        assertFalse(error.message.orEmpty().contains("example"))
    }

    @Test fun amapInterchangeKeepsIntermediateStopsAndIgnoresAlternativeLines() {
        val data = JSONObject("""{"route":{"transits":[{"duration":"1500","cost":"4.00","segments":[
            {"walking":{"distance":"100","steps":[{"instruction":"右转","polyline":"116.4,39.9;116.41,39.92"}]},
             "entrance":{"name":"D口","location":"116.41,39.92"},
             "bus":{"buslines":[{"type":"地铁线路","name":"地铁1号线(甲--乙)","departure_stop":{"name":"甲"},
                 "arrival_stop":{"name":"丁"},"via_stops":[{"name":"丙"}]}]}},
            {"walking":[],"bus":{"buslines":[{"name":"5路(丁--戊)","departure_stop":{"name":"丁"},
                 "arrival_stop":{"name":"戊"},"via_num":"0"},{"name":"另一路"}]}},
            {"walking":{"distance":"30"},"bus":[]}
        ]}]}}""")
        val route = parseJourneys(Provider.AMAP, data, RouteMode.TRANSIT).single()
        assertEquals(listOf(Mode.WALK, Mode.METRO, Mode.BUS, Mode.WALK), route.legs.map { it.mode })
        assertEquals(2, route.legs.first().path.size)
        assertEquals("D口", route.legs.first().entrance?.name)
        assertEquals(route.legs.first().path.last(), route.legs.first().entrance?.point)
        assertEquals("乙", route.legs[1].direction)
        assertEquals(2, route.legs[1].stopCount)
        assertEquals(1, route.legs[2].stopCount)
        assertEquals(130, route.walkingMeters)
        assertEquals("4元", route.fare)
        assertEquals(25, route.minutes)
    }

    @Test fun baiduNestedChoicesHaveOneLegPerStep() {
        val data = JSONObject("""{"result":{"routes":[{"duration":600,"steps":[
            [{"vehicle_info":{"type":5},"distance":20,"instructions":"步行到<b>甲</b>"}],
            [{"vehicle_info":{"type":3,"detail":{"type":1,"name":"1号线","stop_num":4,
              "on_station":"甲","off_station":"乙","end_info":{"end_name":"丙"}}}},{}]
        ]}]}}""")
        val route = parseJourneys(Provider.BAIDU, data, RouteMode.TRANSIT).single()
        assertEquals("步行到甲", route.legs.first().instructions.single())
        assertEquals(Mode.METRO, route.legs.last().mode)
        assertEquals("丙", route.legs.last().direction)
        assertEquals(10, route.minutes)
    }

    @Test fun tencentUsesMinutesFenAndDeltaCoordinates() {
        val data = JSONObject("""{"result":{"routes":[{"duration":13,"price":350,"steps":[
            {"mode":"TRANSIT","lines":[{"vehicle":"SUBWAY","title":"1号线","geton":{"title":"甲"},
             "getoff":{"title":"丙"},"stations":[{"title":"乙"},{"title":"丙"}],"polyline":[39.9,116.4,123,-200]}]}
        ]}]}}""")
        val route = parseJourneys(Provider.TENCENT, data, RouteMode.TRANSIT).single()
        assertEquals(13, route.minutes)
        assertEquals("3.5元", route.fare)
        assertEquals(listOf("乙"), route.legs.single().stops)
        val last = Coords.toGcj(route.legs.single().path.last())
        assertEquals(39.900123, last.lat, 1e-6)
        assertEquals(116.399800, last.lon, 1e-6)
    }

    @Test fun invalidCoordinatesAreNotDisplayedAtZeroAndWalkingRetainsSteps() {
        val client = Online(Provider.AMAP, "")
        val response = JSONObject("""{"pois":[{"name":"无坐标","location":[]},
            {"name":"甲","location":"116.4,39.9","cityname":"北京市","address":[]}]}""")
        val poi = client.parsePlaces(response).single()
        assertEquals("北京", poi.city)
        assertEquals("", poi.detail)
        assertEquals(116.39376, poi.point.lon, 1e-4)
        val walk = JSONObject("""{"route":{"paths":[{"distance":100,"duration":100,
            "steps":[{"instruction":"直行"},{"instruction":"过街"}]}]}}""")
        val route = parseJourneys(Provider.AMAP, walk, RouteMode.WALK).single()
        assertEquals(listOf("直行", "过街"), route.legs.single().instructions)
        assertEquals(2, route.minutes)
    }
}
