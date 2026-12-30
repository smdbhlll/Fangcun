package org.fangcun.map

import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.roundToInt

/** Fields are kept separate so identically named districts in different cities never match. */
data class Region(val province: String = "", val city: String = "", val district: String = "") {
    val label get() = listOf(province, city, district).filter { it.isNotEmpty() }.distinct().joinToString(" · ")

    fun tier(other: Region): Int {
        val sameProvince = province.isNotBlank() && province == other.province
        val sameCity = city.isNotBlank() && city.removeSuffix("市") == other.city.removeSuffix("市") &&
            (sameProvince || province.isBlank() || other.province.isBlank())
        return when {
            sameCity && district.isNotBlank() && district == other.district -> 0
            sameCity -> 1
            sameProvince -> 2
            else -> 3
        }
    }
}

/** Grid cells only reference polygons; the original geometry is stored once. */
class Regions(input: InputStream) {
    private val cells = HashMap<Int, MutableList<Boundary>>()

    init {
        DataInputStream(input.buffered()).use { stream ->
            while (true) {
                val text = stream.readUTF()
                if (text.isEmpty()) break
                val (province, city, district) = text.split('\t')
                val boundary = Boundary(Region(province, city, district), stream)
                for (x in boundary.west / SCALE..boundary.east / SCALE) {
                    for (y in boundary.south / SCALE..boundary.north / SCALE) {
                        cells.getOrPut(x * 180 + y) { ArrayList() }.add(boundary)
                    }
                }
            }
        }
    }

    fun at(point: Point): Region {
        val x = (point.lon * SCALE).roundToInt()
        val y = (point.lat * SCALE).roundToInt()
        val nearby = cells[x / SCALE * 180 + y / SCALE]
        return nearby?.firstOrNull { it.contains(x, y) }?.region ?: Region()
    }

    private class Boundary(val region: Region, stream: DataInputStream) {
        private val rings: Array<IntArray>
        val west: Int
        val east: Int
        val south: Int
        val north: Int

        init {
            var x = stream.readInt()
            var y = stream.readInt()
            var left = x
            var right = x
            var bottom = y
            var top = y
            fun delta(): Int {
                val d = stream.readByte().toInt()
                return if (d == -128) stream.readShort().toInt() else d
            }
            rings = Array(stream.readUnsignedShort()) {
                val ring = IntArray(stream.readUnsignedShort() * 2)
                for (i in ring.indices step 2) {
                    x += delta()
                    y += delta()
                    ring[i] = x
                    ring[i + 1] = y
                    left = minOf(left, x)
                    right = maxOf(right, x)
                    bottom = minOf(bottom, y)
                    top = maxOf(top, y)
                }
                ring
            }
            west = left
            east = right
            south = bottom
            north = top
        }

        fun contains(x: Int, y: Int): Boolean {
            if (x !in west..east || y !in south..north) return false
            var inside = false
            for (ring in rings) {
                var j = ring.size - 2
                for (i in ring.indices step 2) {
                    val ay = ring[i + 1]
                    val by = ring[j + 1]
                    if ((ay > y) != (by > y)) {
                        val crossX = ring[i] + (ring[j] - ring[i]).toDouble() * (y - ay) / (by - ay)
                        if (x < crossX) inside = !inside
                    }
                    j = i
                }
            }
            return inside
        }
    }

    private companion object { const val SCALE = 2500 }
}

internal fun Place.resolvedRegion(regions: Regions?): Region {
    val local = regions?.at(point) ?: Region()
    return Region(
        region.province.ifBlank { local.province },
        region.city.ifBlank { local.city }.ifBlank { city },
        region.district.ifBlank { local.district }
    )
}

internal fun rankPlaces(places: List<Place>, center: Point, regions: Regions?, nearby: Boolean = false): List<Place> {
    val origin = regions?.at(center) ?: Region()
    data class Candidate(val place: Place, val meters: Int, val tier: Int)
    return places.map { place ->
        val region = place.resolvedRegion(regions)
        Candidate(place.copy(region = region), center.distanceTo(place.point), origin.tier(region))
    }.sortedWith(compareBy<Candidate> { if (nearby) 0 else it.tier }.thenBy { it.meters }).map { it.place }
}
