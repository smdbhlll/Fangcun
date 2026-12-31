package org.fangcun.map

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationManager.GPS_PROVIDER
import android.location.LocationRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import kotlin.math.ceil

fun Context.precise() = checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
fun Context.locatable() = precise() || checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED
fun Location.point() = Point(latitude, longitude)
fun Location.ageMillis() = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000
fun Location.precisionLabel() = "±" + distance(ceil(accuracy).toInt())

class LocationAccess(private val host: Ui) {
    private var pending: (() -> Unit)? = null
    private var automatic = false
    private val request = host.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pending
        pending = null
        when {
            host.locatable() -> action?.invoke()
            automatic -> Unit
            host.shouldShowRequestPermissionRationale(ACCESS_COARSE_LOCATION) -> host.toast("可搜索起点或在地图长按选点")
            else -> settings("定位权限已关闭，可在应用设置中开启。", true)
        }
    }
    fun settings(message: String, app: Boolean) {
        AlertDialog.Builder(host.dialogContext()).setMessage(message).setNegativeButton("取消", null)
            .setPositiveButton("打开设置") { _, _ -> openSettings(app) }.show().apply { host.run { styleDialog() } }
    }
    fun openSettings(app: Boolean) {
        val intent = if (app) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${host.packageName}"))
            else Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        runCatching { host.startActivity(intent) }.onFailure { host.toast("请在系统设置中开启定位") }
    }
    fun ensure(onStartup: Boolean = false, action: () -> Unit) {
        if (host.locatable()) return action()
        if (pending != null) return
        fun ask() {
            automatic = onStartup
            pending = action
            request.launch(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION))
        }
        if (host.shouldShowRequestPermissionRationale(ACCESS_COARSE_LOCATION)) {
            AlertDialog.Builder(host.dialogContext()).setMessage("允许定位后可以追踪移动位置、按距离搜索和乘车提醒。建议开启精确位置。")
                .setNegativeButton("取消", null).setPositiveButton("继续") { _, _ -> ask() }.show()
                .apply { host.run { styleDialog() } }
        } else ask()
    }
}

/** Android exposes multi-constellation GNSS (including BeiDou) through GPS_PROVIDER. */
class LocationFeed(private val context: Context,
                   val xiaomi17ProMax: Boolean = isXiaomi17ProMax(Build.MANUFACTURER, Build.MODEL)) : LocationListener {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(Location?) -> Unit>()
    private var navigationListener: ((Location?) -> Unit)? = null
    private var jumpFilter: JumpFilter? = null
    var fastGnss = false
        private set
    var last: Location? = null
        private set
    private var running = false
    val hasGps get() = GPS_PROVIDER in manager.allProviders
    val gpsEnabled get() = manager.isProviderEnabled(GPS_PROVIDER)
    val receiverModel get() = if (Build.VERSION.SDK_INT >= 28) {
        runCatching { manager.gnssHardwareModelName }.getOrNull()?.takeIf { it.isNotBlank() }
    } else null
    // Empty capability lists are common even on multi-band receivers. Actual reception is also evidence.
    private val advertisesBeiDou by lazy {
        Build.VERSION.SDK_INT >= 34 && runCatching {
            manager.gnssCapabilities.gnssSignalTypes.any { it.constellationType == GnssStatus.CONSTELLATION_BEIDOU }
        }.getOrDefault(false)
    }
    private var seenBeiDou = false
    val supportsBeiDou get() = seenBeiDou || advertisesBeiDou
    var reporting = false
        private set
    var lastGps: Location? = null
        private set
    var gpsIntervalMillis: Long? = null
        private set
    private var reportTime = 0L
    private var report: SatelliteReport? = null
    internal val satellites get() = report?.takeIf { SystemClock.elapsedRealtime() - reportTime < 10000 }
    internal val beiDouActive get() = last?.let { it.provider == GPS_PROVIDER && hasRecentBeiDou(it) } == true
    private fun hasRecentBeiDou(location: Location) = recentBeiDou(report?.beidouUsed ?: 0,
        SystemClock.elapsedRealtime() - reportTime, location.ageMillis())
    private var onSatellites: (() -> Unit)? = null
    private val expirePriority = Runnable { onSatellites?.invoke() }
    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            if (!reporting) return
            val gps = lastGps
            val hadPriority = gps != null && hasRecentBeiDou(gps)
            report = SatelliteReport(List(status.satelliteCount) { i ->
                Satellite(status.getConstellationType(i), status.getSvid(i), status.getCn0DbHz(i), status.usedInFix(i),
                    if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i) else null)
            })
            if ((report?.beidou ?: 0) > 0) seenBeiDou = true
            reportTime = SystemClock.elapsedRealtime()
            // On some receivers the first used-in-fix report follows the location callback.
            if (!hadPriority && gps != null && last?.provider != GPS_PROVIDER && hasRecentBeiDou(gps)) {
                val lag = (last?.elapsedRealtimeNanos ?: 0) - gps.elapsedRealtimeNanos
                if (lag <= 150_000_000L && last != null) onLocationChanged(gps)
            }
            main.removeCallbacks(expirePriority)
            if ((report?.beidouUsed ?: 0) > 0) main.postDelayed(expirePriority, 2100)
            onSatellites?.invoke()
        }
        override fun onStopped() {
            if (reporting) resetSatellites()
        }
    }
    fun observeSatellites(callback: (() -> Unit)?) {
        onSatellites = callback
    }
    // The feed owns status updates even when only the background navigation service remains.
    // Register before starting GPS and unregister before stopping it on Android 16.
    private fun setReporting(requested: Boolean) {
        if (requested == reporting) return
        if (requested) {
            try {
                reporting = manager.registerGnssStatusCallback(gnss, main)
            } catch (_: SecurityException) {
                reporting = false
            } catch (_: RuntimeException) { /* Continue with system location if status is unavailable. */ }
        } else {
            reporting = false
            try { manager.unregisterGnssStatusCallback(gnss) } catch (_: SecurityException) { }
            resetSatellites()
        }
    }
    private fun resetSatellites() {
        main.removeCallbacks(expirePriority)
        report = null
        lastGps = null
        gpsIntervalMillis = null
        onSatellites?.invoke()
    }
    private val timeout = Runnable {
        last = null
        listeners.toList().forEach { it(null) }
    }
    private val expiryMillis get() = if (jumpFilter != null) 6000L else 30000L

    private fun scheduleExpiry(location: Location): Boolean {
        main.removeCallbacks(timeout)
        val remaining = expiryMillis - location.ageMillis()
        if (remaining <= 0) {
            timeout.run()
            return false
        }
        main.postDelayed(timeout, remaining)
        return true
    }

    val enabled: Boolean get() = try {
        manager.getProviders(true).any { it == "gps" || it == "network" || it == "fused" }
    } catch (_: SecurityException) { false }

    private fun request(provider: String, fast: Boolean = false): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                val interval = if (fast) 500L else 1000L
                val req = LocationRequest.Builder(interval).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                    .setMinUpdateIntervalMillis(if (fast) 400L else 700L).build()
                manager.requestLocationUpdates(provider, req, context.mainExecutor, this)
            } else {
                manager.requestLocationUpdates(provider, 1000L, 0f, this, Looper.getMainLooper())
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun subscribe(listener: (Location?) -> Unit, navigation: RouteMode? = null): Boolean {
        if (!context.locatable()) return false
        setReporting(context.precise())
        if (!listeners.add(listener)) return running
        if (navigation != null) navigationListener = listener
        if (navigation == RouteMode.DRIVE) jumpFilter = JumpFilter()
        val fast = navigation != null && xiaomi17ProMax && context.precise() && hasGps && Build.VERSION.SDK_INT >= 31
        if (running) {
            if (fast) fastGnss = request(GPS_PROVIDER, fast = true)
            val current = last
            if (current != null && scheduleExpiry(current)) listener(current)
            return true
        }
        val providers = manager.allProviders.filter { it == GPS_PROVIDER || it == "network" || it == "fused" }.toMutableSet()
        // The public fused provider can be omitted from getAllProviders on Android 12+.
        if (Build.VERSION.SDK_INT >= 31 && manager.hasProvider(LocationManager.FUSED_PROVIDER)) {
            providers.add(LocationManager.FUSED_PROVIDER)
        }
        for (name in providers) {
            if (fast && name == GPS_PROVIDER) fastGnss = request(name, fast = true)
            if ((name == GPS_PROVIDER && fastGnss) || request(name)) running = true
        }
        if (!running) {
            unsubscribe(listener)
            return false
        }
        if (enabled) {
            val recent = providers.filter { manager.isProviderEnabled(it) }
                .mapNotNull { provider ->
                    try {
                        manager.getLastKnownLocation(provider)
                    } catch (_: SecurityException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                }
                .filter { it.ageMillis() in 0..minOf(10000L, expiryMillis) && it.hasAccuracy() && it.accuracy > 0 }
            lastGps = recent.firstOrNull { it.provider == GPS_PROVIDER }
            recent.sortedBy { it.provider != GPS_PROVIDER }.minByOrNull { it.accuracy }?.let(::onLocationChanged)
        }
        return true
    }
    fun unsubscribe(listener: (Location?) -> Unit) {
        if (!listeners.remove(listener)) return
        if (listener == navigationListener) {
            navigationListener = null
            jumpFilter = null
            if (fastGnss && listeners.isNotEmpty()) request(GPS_PROVIDER)
            fastGnss = false
            if (listeners.isNotEmpty()) last?.let(::scheduleExpiry)
        }
        if (listeners.isNotEmpty()) return
        main.removeCallbacks(timeout)
        running = false
        setReporting(false)
        try { manager.removeUpdates(this) } catch (_: SecurityException) { }
        last = null
        lastGps = null
        gpsIntervalMillis = null
    }
    override fun onLocationChanged(location: Location) {
        if (!running || !location.hasAccuracy() || location.accuracy <= 0 || !location.accuracy.isFinite() ||
            location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0 ||
            location.ageMillis() !in -1000L until minOf(15000L, expiryMillis)) return
        if (location.provider == GPS_PROVIDER && location.elapsedRealtimeNanos > (lastGps?.elapsedRealtimeNanos ?: 0)) {
            gpsIntervalMillis = lastGps?.let { (location.elapsedRealtimeNanos - it.elapsedRealtimeNanos) / 1_000_000 }
                ?.takeIf { it in 1..5000 }
            lastGps = location
        }
        val old = last
        if (old != null) {
            val elapsed = (location.elapsedRealtimeNanos - old.elapsedRealtimeNanos) / 1_000_000
            if (navigationListener != null && elapsed < -150) return
            val satellite = if (location.provider == GPS_PROVIDER) location else old
            if (!acceptFix(old.provider, old.accuracy, location.provider, location.accuracy, elapsed,
                    hasRecentBeiDou(satellite), fastGnss)) return
            if (jumpFilter?.accept(old.point(), old.accuracy, location.point(), location.accuracy,
                    elapsed.coerceAtLeast(0), location.elapsedRealtimeNanos / 1_000_000) == false) return
        }
        last = location
        if (scheduleExpiry(location)) listeners.toList().forEach { it(location) }
    }
    override fun onProviderDisabled(provider: String) {
        if (provider == GPS_PROVIDER) resetSatellites()
        if (running && (!enabled || last?.provider == provider)) {
            main.removeCallbacks(timeout)
            timeout.run()
        }
    }
    override fun onProviderEnabled(provider: String) = Unit
    @Deprecated("Android 10") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
}
