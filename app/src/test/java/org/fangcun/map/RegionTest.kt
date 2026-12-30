package org.fangcun.map

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class RegionTest {
    private val regions = Regions(File("src/main/assets/transit/regions.bin").inputStream())

    @Test fun rankByLocalDistrictThenCityThenProvince() {
        val center = Point(23.128, 113.264)
        val here = regions.at(center)
        assertEquals(Region("广东省", "广州市", "越秀区"), here)
        val places = listOf(
            Place("长沙", Point(28.2, 112.98)),
            Place("深圳", Point(22.54, 114.05)),
            Place("天河", Point(23.129, 113.33)),
            Place("越秀公园", Point(23.14, 113.26))
        )
        assertEquals(listOf("越秀公园", "天河", "深圳", "长沙"), rankPlaces(places, center, regions).map { it.name })
    }

    @Test fun nearestOfSameNamePrecedesRailOrFavoriteBias() {
        val transit = Transit(File("src/main/assets/transit/network.tsv").bufferedReader(), regions)
        val bus = transit.stations.first { it.name == "北京西站" && it.detail.startsWith("公交") }
        val distant = Place("北京西站", Point(31.2, 121.4))
        val found = transit.search("北京西站", bus.point, favorites = listOf(distant))
        assertEquals(bus.point, found.first().point)
    }
}
