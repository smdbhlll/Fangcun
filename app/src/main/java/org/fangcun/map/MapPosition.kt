package org.fangcun.map

import android.location.Location
import android.view.View
import android.widget.TextView

class MapPosition(private val host: MainActivity) {
    val access = LocationAccess(host)
    private val feed get() = host.app.positions
    private var visible = false
    private var tracking = true
    var centered = true
        private set
    private var zoomToFix = true
    private var sensorAngle: Float? = null
    private var fix: Location? = null
    private var lastMarker: Point? = null
    private var pending: Page? = null
    private var accuracyLabel: TextView? = null
    private var directionLabel: TextView? = null
    private val compass = Heading(host) { angle -> sensorAngle = angle; orient() }
    private var follow = host.prefs.getBoolean("follow", false)
    private var previewNorthUp = false
    private val rotate get() = follow && !previewNorthUp
    private fun direction() = if (rotate) "跟随朝向" else "北向锁定"
    private val searching get() = host.page == Page.SEARCH || host.page == Page.CITY
    private val riding get() = host.app.ride != null
    private val showBearing get() = (host.page == Page.HOME && (tracking || riding)) || host.page == Page.RIDE
    val current: Point? get() = fix?.takeIf { host.locatable() && it.ageMillis() < 30000 }?.point()
    // A recent search origin can still seed a route after live tracking ends.
    val marker: Point? get() {
        if (!host.locatable() || !(tracking || riding || searching)) return null
        // An expired fix is only a visual reference. Routing still requires a live fix.
        return current ?: lastMarker?.takeIf { (tracking || riding) && feed.enabled }
    }
    private val update: (Location?) -> Unit = update@{ location ->
        if (host.page == Page.SATELLITES && !tracking && !riding) return@update
        fix = location
        if (location != null || !feed.enabled) lastMarker = location?.point()
        location?.let {
            compass.position(it.point())
            if (centered && !searching) center(it)
            if (it.accuracy < 25 || !host.precise()) commitField()
            if (host.page == Page.PLAN && host.waitingForOrigin && pending == null) {
                host.stage.post { host.useLocatedOrigin() }
            }
        }
        orient()
        refreshStatus()
        host.overlays()
        host.refreshSearch?.invoke()
    }
    private fun center(location: Location) {
        val level = when {
            !zoomToFix -> host.map.zoom
            location.accuracy > 500 -> 13.0
            host.page == Page.RIDE && host.app.ride?.mode == RouteMode.DRIVE -> 16.5
            host.page == Page.RIDE && host.app.ride?.mode?.cycling == true -> 17.0
            host.page == Page.RIDE -> if (host.app.ride?.road != null) 17.5 else 15.0
            else -> 16.0
        }
        zoomToFix = location.accuracy > 500 && host.precise()
        if (host.map.center.distanceTo(location.point()) > 0 || host.map.zoom != level) host.map.move(location.point(), level)
    }
    private val delayedSelection = Runnable {
        if (current == null && pending != null) {
            pending = null
            host.toast("暂时无法定位，请到开阔处重试或手动选点")
        } else commitField()
    }
    private fun commitField() {
        val source = pending ?: return
        val point = current ?: return
        host.stage.removeCallbacks(delayedSelection)
        pending = null
        host.stage.post {
            if (host.page == source && visible) {
                host.map.move(point, 16.0)
                host.choose(point.myLocation(host.city))
            }
        }
    }
    fun locate(asField: Boolean) {
        val source = host.page
        access.ensure {
            if (host.page != source) return@ensure
            if (!feed.enabled) access.settings("请开启系统定位，建议同时允许精确位置。", false)
            if (asField && source == Page.SEARCH && host.field == Field.PLACE) {
                tracking = true
                host.show(Page.HOME)
                recenter()
                return@ensure
            } else if (asField) {
                pending = source
                host.stage.removeCallbacks(delayedSelection)
                host.stage.postDelayed(delayedSelection, 10000)
                host.toast("正在获取位置…")
            } else if (!searching) {
                tracking = true
                recenter()
                host.render()
            }
            sync()
            if (asField && ((fix?.accuracy ?: Float.MAX_VALUE) < 25 || !host.precise())) commitField()
        }
    }
    fun preview() {
        centered = false
        previewNorthUp = host.page == Page.RIDE
        directionLabel?.text = direction()
        orient()
    }
    fun recenter() {
        centered = true
        previewNorthUp = false
        directionLabel?.text = direction()
        orient()
        zoomToFix = true
        if (current != null) fix?.let(::center)
        else marker?.let { host.map.move(it, host.map.zoom) }
    }
    fun pan() { centered = false }
    fun start() {
        visible = true
        sync()
        if (!host.prefs.getBoolean("startupLocationAsked", false)) {
            host.prefs.edit().putBoolean("startupLocationAsked", true).apply()
            if (!host.locatable()) access.ensure(onStartup = true) { sync() }
        }
    }
    fun stop() {
        visible = false
        pending = null
        host.stage.removeCallbacks(delayedSelection)
        sync()
    }
    fun sync() {
        if (host.page != Page.RIDE) previewNorthUp = false
        if (pending != host.page) pending = null
        val detecting = host.page == Page.SATELLITES && host.precise()
        val monitor = tracking || riding || detecting
        feed.observeSatellites(if (visible && monitor) ::refreshStatus else null)
        if (visible && host.locatable() && (monitor || searching || pending != null)) {
            feed.subscribe(update)
        } else {
            feed.unsubscribe(update)
            if (!host.locatable() || (!tracking && !riding)) lastMarker = null
        }
        if (visible && showBearing) compass.start() else {
            compass.stop()
            sensorAngle = null
        }
        orient()
        refreshStatus()
    }
    private fun orient() {
        val course = fix?.takeIf { it.hasBearing() && it.speed >= 0.7f }?.bearing
        val angle = if (host.app.ride?.mode?.vehicle == true) course ?: sensorAngle else sensorAngle ?: course
        host.map.orientation(angle, showBearing && rotate, fix?.accuracy)
    }
    private fun refreshStatus() {
        val label = accuracyLabel ?: return
        val report = feed.satellites
        label.text = when {
            !host.locatable() -> "允许定位"
            !feed.enabled -> "开启定位"
            !host.precise() -> "大致位置"
            current == null && marker != null -> "上次位置"
            current == null -> "等待定位"
            else -> fix!!.precisionLabel()
        } + when {
            !host.precise() || report == null || report.beidou == 0 -> ""
            feed.beiDouActive -> " · 北斗 ${report.beidouUsed}"
            report.beidouUsed == 0 -> " · 发现北斗"
            else -> ""
        }
    }
    fun stopButton(): View? {
        if (!tracking || riding) return null
        return host.button("停止跟踪", plain = true) {
            tracking = false
            centered = false
            fix = null
            lastMarker = null
            host.back()
        }
    }
    fun controls(): View? = with(host) {
        accuracyLabel = null
        directionLabel = null
        if (!showBearing) return null
        row().apply {
            card(14)
            val bearing = row().apply {
                pad(10, 0)
                add(glyph(Icon.Compass, accent, 18), dp(20), dp(22))
                gap(4)
                directionLabel = label(direction(), 13, accent, true)
                add(directionLabel!!, WRAP)
                hit {
                    follow = !rotate
                    previewNorthUp = false
                    prefs.edit().putBoolean("follow", follow).apply()
                    directionLabel?.text = direction()
                    if (follow && sensorAngle == null) toast("等待方向传感器或移动方向")
                    orient()
                }
            }
            add(bearing, WRAP, dp(44))
            add(View(context).apply { setBackgroundColor(0x4066948C) }, dp(1), dp(18))
            accuracyLabel = label("", 13, ink, true).apply {
                pad(12, 0)
                hit {
                    when {
                        !locatable() -> locate()
                        !feed.enabled -> access.openSettings(false)
                        else -> show(Page.SATELLITES)
                    }
                }
            }
            add(accuracyLabel!!, WRAP, dp(44))
            refreshStatus()
        }
    }
}
