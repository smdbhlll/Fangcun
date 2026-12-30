package org.fangcun.map

import kotlin.math.*

/** All coordinates in the app are WGS84. Translate only at service boundaries. */
object Coords {
    private const val AXIS = 6378245.0
    private const val ECCENTRICITY_SQUARED = 0.006693421622965943

    fun toGcj(p: Point): Point {
        if (p.lon !in 72.004..137.8347 || p.lat !in 0.8293..55.8271) return p
        val x = p.lon - 105.0
        val y = p.lat - 35.0
        val ripple = (20.0 * sin(6 * x * PI) + 20.0 * sin(2 * x * PI)) * 2 / 3
        val lat = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x)) + ripple +
            (20 * sin(y * PI) + 40 * sin(y * PI / 3) + 160 * sin(y * PI / 12) + 320 * sin(y * PI / 30)) * 2 / 3
        val lon = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x)) + ripple +
            (20 * sin(x * PI) + 40 * sin(x * PI / 3) + 150 * sin(x * PI / 12) + 300 * sin(x * PI / 30)) * 2 / 3
        val radians = Math.toRadians(p.lat)
        val scale = 1 - ECCENTRICITY_SQUARED * sin(radians).pow(2)
        val radius = AXIS / sqrt(scale)
        val meridian = radius * (1 - ECCENTRICITY_SQUARED) / scale
        return Point(p.lat + Math.toDegrees(lat / meridian), p.lon + Math.toDegrees(lon / (radius * cos(radians))))
    }

    fun fromGcj(p: Point): Point {
        var guess = p
        repeat(3) {
            val projected = toGcj(guess)
            guess = Point(guess.lat + (p.lat - projected.lat), guess.lon + (p.lon - projected.lon))
        }
        return guess
    }

    // The provider raster is in GCJ-02 Web Mercator or BD-09 ellipsoidal Mercator.
    // Express its axes as equivalent Web Mercator angles for the shared camera.
    fun project(point: Point, provider: Provider?): Point {
        if (provider == null) return point
        val gcj = toGcj(point)
        if (provider != Provider.BAIDU) return gcj
        val frequency = PI * 3000 / 180
        val radius = hypot(gcj.lon, gcj.lat) + 0.00002 * sin(gcj.lat * frequency)
        val theta = atan2(gcj.lat, gcj.lon) + 0.000003 * cos(gcj.lon * frequency)
        val lon = radius * cos(theta) + 0.0065
        return sdkToMap(Point(radius * sin(theta) + 0.006, lon), provider)
    }

    // Baidu's native camera uses BD-09 latitude, while MapFrame uses the equivalent
    // spherical Mercator angle. The other two native cameras already use GCJ-02.
    private const val BAIDU_E = 0.08227185422

    fun sdkToMap(point: Point, provider: Provider): Point {
        if (provider != Provider.BAIDU) return point
        val lat = Math.toRadians(point.lat.coerceIn(-89.99, 89.99))
        val y = asinh(tan(lat)) - BAIDU_E * atanh(BAIDU_E * sin(lat))
        return Point(Math.toDegrees(atan(sinh(y))), point.lon)
    }

    fun mapToSdk(point: Point, provider: Provider): Point {
        if (provider != Provider.BAIDU) return point
        val y = asinh(tan(Math.toRadians(point.lat)))
        var lat = Math.toRadians(point.lat)
        repeat(5) { lat = atan(sinh(y + BAIDU_E * atanh(BAIDU_E * sin(lat)))) }
        return Point(Math.toDegrees(lat), point.lon)
    }

    fun unproject(point: Point, provider: Provider?): Point {
        if (provider == null) return point
        if (provider != Provider.BAIDU) return fromGcj(point)
        var guess = point
        repeat(5) {
            val mapped = project(guess, provider)
            guess = Point(guess.lat + point.lat - mapped.lat, guess.lon + point.lon - mapped.lon)
        }
        return guess
    }
}
