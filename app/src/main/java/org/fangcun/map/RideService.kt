package org.fangcun.map

import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.util.concurrent.Executors

/** One trip per app process. Location subscriptions and controls run on the main looper. */
class Fangcun : Application() {
    internal val walkingMaps by lazy { WalkingMaps(this) }
    internal val cityMaps by lazy { CityMaps(this) }
    val positions by lazy { LocationFeed(this) }
    var pending: Navigation? = null
    var ride: Navigation? = null
    var changed: (() -> Unit)? = null
    var speechStatus = "连接耳机后自动播报"
}

class RideService : Service() {
    companion object {
        const val START = "org.fangcun.map.START_RIDE"
        const val STOP = "org.fangcun.map.STOP_RIDE"
        const val CONFIRM = "org.fangcun.map.CONFIRM_STOP"
        const val NEXT = "org.fangcun.map.NEXT_STOP"
        const val PREVIOUS = "org.fangcun.map.PREVIOUS_STOP"
        const val TRAFFIC = "org.fangcun.map.TRAFFIC"
        const val REPLAN = "org.fangcun.map.REPLAN"
        private const val NOTIFICATION = 73
    }
    private val app get() = application as Fangcun
    private val main = Handler(Looper.getMainLooper())
    private val autoFinish = Runnable { end() }
    private val expireLane = Runnable {
        app.ride?.road?.expireLane()
        publish()
    }
    private val walkAfterStop = Runnable {
        val trip = app.ride ?: return@Runnable
        if (trip.road == null && trip.hasFollowingWalk) {
            trip.step(true, SystemClock.elapsedRealtime())
            publish()
        }
    }
    private val notification by lazy { RideNotification(this) }
    private var speech: RideSpeech? = null
    private var published: RideState? = null
    private var roadState: RoadState? = null
    private var lastNotice = 0L
    private var finishing = false
    private val worker = Executors.newSingleThreadExecutor()
    private val storage by lazy { Storage(this) }
    private var nextAutoReplan = 0L
    private var replanId = 0
    private var checkingTraffic = false
    private var nextTraffic = SystemClock.elapsedRealtime() + 180000L

    private fun Navigation.updateFrom(fix: Location?) {
        // Device orientation can differ from the vehicle's course, especially in a pocket.
        val course = fix?.takeIf {
            mode == RouteMode.DRIVE && it.ageMillis() in 0..1500 && it.hasSpeed() && it.speed >= 3f && it.hasBearing() &&
                it.bearing.isFinite() && (!it.hasBearingAccuracy() || it.bearingAccuracyDegrees <= 30f)
        }?.bearing
        val wasReached = radiusReached
        update(fix?.point(), fix?.accuracy ?: Float.MAX_VALUE, SystemClock.elapsedRealtime(), course)
        if (mode == RouteMode.DRIVE) {
            main.removeCallbacks(expireLane)
            if (road?.state?.estimatedLane != null && fix != null) {
                main.postDelayed(expireLane, (2000 - fix.ageMillis()).coerceIn(0L, 2000L))
            }
        }
        if (!wasReached && radiusReached) {
            val message = "已进入「${destination.name}」周围 ${distance(destinationRadius)} 范围"
            notification.arrival(message)
            if (!finished) speech?.announce(message)
            Toast.makeText(this@RideService, message, Toast.LENGTH_LONG).show()
        }
    }

    private val location: (Location?) -> Unit = { fix ->
        val trip = app.ride
        trip?.updateFrom(fix)
        val phase = trip?.road?.state?.phase
        if (checkingTraffic && phase != RoadPhase.MOVING) {
            checkingTraffic = false
            replanId++
            trip?.replanStatus = ""
        }
        if (trip != null && phase == RoadPhase.OFF_ROUTE) {
            if (trip.autoReplan && !trip.replanning &&
                (trip.journey.walkSource == WalkSource.LOCAL || storage.queryProvider == trip.provider) &&
                SystemClock.elapsedRealtime() >= nextAutoReplan) replan(trip)
        } else if (trip != null && !checkingTraffic && !trip.replanning && trip.autoTraffic && phase == RoadPhase.MOVING &&
            SystemClock.elapsedRealtime() >= nextTraffic && (trip.road?.state?.remaining ?: 0) > 300) {
            replan(trip, traffic = true)
        } else if (trip != null && !checkingTraffic && trip.replanStatus.isNotEmpty()) {
            replanId++
            trip.replanStatus = ""
        }
        publish()
    }

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                val tracker = app.pending
                app.pending = null
                if (tracker != null && app.ride == null && locatable()) {
                    app.ride = tracker
                    try {
                        publish()
                    } catch (_: SecurityException) {
                        Toast.makeText(this, "请在方寸前台授权定位后重试", Toast.LENGTH_SHORT).show()
                        return end()
                    }
                    speech = RideSpeech(this) { message ->
                        if (message != app.speechStatus) {
                            app.speechStatus = message
                            app.changed?.invoke()
                        }
                    }
                    speech?.announce(tracker.road?.state?.prompt ?: tracker.transit?.state?.message.orEmpty())
                    app.positions.subscribe(location, navigation = tracker.mode)
                }
            }
            CONFIRM -> {
                app.ride?.confirmStop(intent.getIntExtra("line", -1), intent.getIntExtra("stop", -1), SystemClock.elapsedRealtime())
                publish()
            }
            NEXT, PREVIOUS -> {
                app.ride?.step(intent.action == NEXT, SystemClock.elapsedRealtime())
                publish()
            }
            REPLAN -> app.ride?.let { replan(it) }
            TRAFFIC -> app.ride?.let { replan(it, traffic = true) }
            else -> return end()
        }
        if (app.ride == null) return end()
        return START_NOT_STICKY
    }

    private fun replan(trip: Navigation, traffic: Boolean = false) {
        val phase = if (traffic) RoadPhase.MOVING else RoadPhase.OFF_ROUTE
        if (trip.transit != null || trip.road?.state?.phase != phase || trip.replanning) return
        if (traffic && (!trip.liveDriving || storage.queryProvider != trip.provider)) return
        val fix = app.positions.last?.takeIf { it.ageMillis() < 15000 && it.accuracy <= 40 } ?: return
        val from = fix.point().myLocation()
        val provider = trip.provider
        val plan = trip.journey
        val roads = trip.offlineRoads
        val request = ++replanId
        checkingTraffic = traffic
        if (!traffic) nextAutoReplan = SystemClock.elapsedRealtime() + 30000
        nextTraffic = SystemClock.elapsedRealtime() + 180000L
        trip.replanStatus = Navigation.REPLANNING
        app.changed?.invoke()
        worker.execute {
            val result = runCatching {
                if (plan.walkSource == WalkSource.LOCAL) {
                    roads?.route(from, trip.destination, trip.mode, trip.preference, plan.avoidSteps)
                } else storage.roadRoutes(provider, from, trip.destination, trip.mode, trip.preference).firstOrNull()
            }
            main.post {
                if (request != replanId || app.ride !== trip) return@post
                checkingTraffic = false
                if (trip.road?.state?.phase != phase || traffic && storage.queryProvider != provider) {
                    trip.replanStatus = ""
                    app.changed?.invoke()
                    return@post
                }
                val cooldown = result.exceptionOrNull() as? Osrm.Cooldown
                if (cooldown != null) {
                    nextAutoReplan = SystemClock.elapsedRealtime() + cooldown.delayMillis
                    trip.replanStatus = if (trip.autoReplan) "等待重新规划…" else "请稍后点击重新规划"
                    app.changed?.invoke()
                    return@post
                }
                val route = result.getOrNull()
                if (route != null && trip.replaceRoad(route)) {
                    trip.replanStatus = ""
                    trip.updateFrom(app.positions.last)
                    publish(routeChanged = true)
                } else {
                    trip.replanStatus = if (traffic) "路况更新失败，继续原路线" else "重新规划失败，请重试"
                    app.changed?.invoke()
                }
            }
        }
    }

    private fun publish(routeChanged: Boolean = false) {
        val trip = app.ride ?: return
        val road = trip.road
        val initial = roadState == null && published == null
        val now = SystemClock.elapsedRealtime()
        val notice = if (road != null) {
            val state = road.state
            val old = roadState
            if (old == state && !routeChanged) return
            val announce = routeChanged || old?.announcement != state.announcement
            if (announce) speech?.announce(if (trip.finished) "已到达${road.target}" else state.speech)
            main.removeCallbacks(walkAfterStop)
            roadState = state
            published = null
            if (!announce && now - lastNotice < 4000) {
                app.changed?.invoke()
                return
            }
            notification.roadState(road)
        } else {
            val state = trip.transit?.state ?: return
            val old = published
            if (state == old) return
            val changedStation = old?.line !== state.line || old.index != state.index
            if (changedStation) {
                main.removeCallbacks(walkAfterStop)
                if (trip.hasFollowingWalk) main.postDelayed(walkAfterStop, 10000L)
            }
            val alert = state.reminder.isNotEmpty() && (changedStation || old?.reminder != state.reminder)
            if (changedStation || alert) speech?.announce(state.message)
            if (alert && storage.prefs.getBoolean("rideVibrate", true)) {
                val pulse = if (state.remaining == 0) 450L else 200L
                @Suppress("DEPRECATION")
                getSystemService(android.os.Vibrator::class.java)?.vibrate(
                    android.os.VibrationEffect.createOneShot(pulse, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            }
            published = state
            roadState = null
            val leg = state.line.leg
            notification.build(leg.title, state.station, state.remaining, state.line.count, leg.to, state.status,
                if (state.remaining == 0) state.message else state.reminder)
        }
        lastNotice = now
        if (initial) {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(NOTIFICATION, notice)
        } else {
            try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notice) }
            catch (_: SecurityException) { /* User turned off notifications mid-trip. */ }
        }
        if (trip.finished != finishing) {
            finishing = trip.finished
            main.removeCallbacks(autoFinish)
            if (finishing) main.postDelayed(autoFinish, 90_000)
        }
        app.changed?.invoke()
    }
    private fun end(): Int {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        replanId++
        worker.shutdownNow()
        main.removeCallbacksAndMessages(null)
        app.positions.unsubscribe(location)
        getSystemService(NotificationManager::class.java).cancel(RideNotification.ARRIVAL)
        speech?.close()
        app.speechStatus = "连接耳机后自动播报"
        app.ride = null
        app.changed?.invoke()
        super.onDestroy()
    }
}
