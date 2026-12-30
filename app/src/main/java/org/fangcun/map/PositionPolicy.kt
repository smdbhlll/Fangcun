package org.fangcun.map

import android.location.LocationManager.GPS_PROVIDER

internal fun isXiaomi17ProMax(manufacturer: String, model: String): Boolean {
    if (!manufacturer.trim().equals("Xiaomi", ignoreCase = true)) return false
    return model.filter { it.isLetterOrDigit() }.uppercase() in
        setOf("2509FPN0BC", "XIAOMI17PROMAX", "17PROMAX")
}

// usedInFix describes the receiver's latest solution. It has no timestamp for a particular Location.
internal fun recentBeiDou(used: Int, statusAge: Long, fixAge: Long): Boolean =
    used > 0 && statusAge in 0..2000 && fixAge in 0..2000

/** Allow only a small accuracy trade-off for recent GNSS with BeiDou participation. */
internal fun acceptFix(previous: String?, accuracy: Float, provider: String?, nextAccuracy: Float,
                       elapsed: Long, beiDou: Boolean = false, fast: Boolean = false): Boolean {
    val preferSatellite = provider == GPS_PROVIDER && previous != GPS_PROVIDER
    if (beiDou && elapsed in -150L..1499L && previous != provider) {
        if (preferSatellite && comparable(nextAccuracy, accuracy)) return true
        if (previous == GPS_PROVIDER && comparable(accuracy, nextAccuracy)) return false
    }
    if (elapsed < 0) return preferSatellite && elapsed >= -1500 && nextAccuracy < accuracy
    val minInterval = if (fast && provider == GPS_PROVIDER) 400 else 500
    if (elapsed < minInterval && nextAccuracy >= accuracy) return preferSatellite && nextAccuracy == accuracy
    if (elapsed < 5000 && previous != provider) {
        if (nextAccuracy > accuracy || (previous == GPS_PROVIDER && nextAccuracy == accuracy)) return false
    }
    return elapsed >= 10000 || nextAccuracy <= maxOf(accuracy * 2.5f, accuracy + 20f)
}

private fun comparable(gnss: Float, alternative: Float) =
    gnss <= 15f && gnss <= alternative + minOf(2f, alternative * 0.3f)

/** Hold a single implausible jump during road navigation. A second consistent fix can relocate. */
internal class JumpFilter {
    private var candidate: Point? = null
    private var candidateTime = 0L

    fun accept(previous: Point, accuracy: Float, point: Point, nextAccuracy: Float,
               elapsed: Long, time: Long): Boolean {
        val uncertainty = accuracy + nextAccuracy
        val jump = elapsed in 0..3000 && previous.distanceTo(point) > uncertainty + 12 + 70 * elapsed / 1000
        if (jump) {
            val gap = time - candidateTime
            val other = candidate
            if (other == null || gap !in 200..3000 || other.distanceTo(point) > uncertainty + 70 * gap / 1000) {
                if (other == null || gap >= 200) {
                    candidate = point
                    candidateTime = time
                }
                return false
            }
        }
        candidate = null
        return true
    }
}
