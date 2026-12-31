package org.fangcun.map

import android.content.Context
import android.graphics.Point as Pixel
import android.graphics.RectF
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.baidu.mapapi.SDKInitializer
import com.tencent.tencentmap.mapsdk.maps.TencentMapInitializer
import kotlin.math.roundToInt

/** Native gestures drive the map surface. Only app actions send camera commands back to it. */
internal abstract class VectorLayer(protected val host: FrameLayout, private val provider: Provider,
                                    private val redraw: () -> Unit, private val status: (String?) -> Unit) {
    private data class Camera(val point: Point, val zoom: Float, val bearing: Float)
    protected abstract val view: View
    protected open val initialized get() = true
    private var closed = false
    private var resumed = false
    private var loaded = false
    private var error: String? = null
    private var pending: Camera? = null
    private var lastCamera: Camera? = null
    private var zoomOffset: Double? = null
    var minimumZoom = 3.0
        private set
    private var appliedTraffic = false
    private var appliedDark: Boolean? = null
    private var appliedSatellite = false
    private var logoLeft = -1
    private var logoBottom = -1
    private var moveRequested = true
    private var nativeGesture = false
    private var needsProjection = true
    var displayed: MapFrame? = null
        private set
    private val timeout = Runnable {
        if (!loaded && error == null) report("请检查网络、Android 密钥和应用绑定信息")
    }

    protected abstract fun create(key: String, dark: Boolean)
    protected abstract fun onResume()
    protected abstract fun onPause()
    protected abstract fun destroy()
    protected abstract fun traffic(enabled: Boolean)
    protected abstract fun theme(dark: Boolean, satellite: Boolean)
    protected abstract fun logo(left: Int, bottom: Int)
    protected abstract fun move(point: Point, zoom: Float, bearing: Float)
    protected abstract fun sample(pixel: Pixel): Point?
    protected abstract fun minCameraZoom(): Float
    protected abstract fun cameraZoom(): Float
    abstract fun clearCache(done: (Boolean) -> Unit)
    open fun lowMemory() = Unit

    fun open(key: String, dark: Boolean) {
        create(key, dark)
        view.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (!closed && (r - l != oldR - oldL || b - t != oldB - oldT)) {
                displayed = null
                pending = null
                lastCamera = null
                zoomOffset = null
                minimumZoom = 3.0
                needsProjection = true
                requestMove()
                redraw()
            }
        }
        host.addView(view)
    }

    protected fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!closed) action()
        } else host.post { if (!closed) action() }
    }

    protected fun report(message: String?) {
        if (error != message) {
            error = message
            status(message)
        }
    }

    protected fun ready() {
        if (loaded) return
        loaded = true
        host.removeCallbacks(timeout)
        needsProjection = true
        resetLogo()
        report(null)
    }

    protected fun resetLogo() {
        logoLeft = -1
        redraw()
    }

    fun resume() {
        if (resumed || closed) return
        resumed = true
        onResume()
        requestMove()
        resetLogo()
        if (!loaded) host.postDelayed(timeout, 12_000)
    }

    fun pause() {
        if (!resumed) return
        host.removeCallbacks(timeout)
        resumed = false
        onPause()
    }

    fun close() {
        closed = true
        pause()
        host.removeAllViews()
        destroy()
    }

    fun touch(event: MotionEvent) {
        if (!resumed || !initialized) return
        if (event.actionMasked == MotionEvent.ACTION_DOWN) nativeGesture = true
        view.dispatchTouchEvent(event)
    }

    fun requestMove() {
        nativeGesture = false
        moveRequested = true
    }

    protected fun cameraChanged(point: Point, zoom: Float, bearing: Float, finished: Boolean) = onMain {
        if (!resumed) return@onMain
        if (!zoom.isFinite() || !bearing.isFinite() || !point.lat.isFinite() || !point.lon.isFinite()) return@onMain
        val next = Camera(point, zoom, bearing)
        if (!finished && next == lastCamera) return@onMain
        val schedule = pending == null
        pending = next
        lastCamera = next
        needsProjection = finished || zoomOffset == null
        if (schedule) redraw()
    }

    private fun projection(frame: MapFrame): MapFrame? {
        val x = frame.width / 2
        val y = frame.height / 2
        val span = minOf(x - 1, 512)
        if (span <= 0 || y == 0) return null
        val mid = sample(Pixel(x, y)) ?: return null
        val right = sample(Pixel(x + span, y)) ?: return null
        return frame.fromSdkAxis(Coords.sdkToMap(mid, provider), Coords.sdkToMap(right, provider), span)
    }

    /** Consume only the last callback in a display frame. Calibrate SDK pixel scale once per layout. */
    fun sync(frame: MapFrame, bounds: RectF, dark: Boolean, satellite: Boolean, showTraffic: Boolean, gesture: (MapFrame) -> Unit): MapFrame {
        if (!resumed || !initialized || view.width != frame.width || view.height != frame.height) return frame
        if (appliedDark != dark || appliedSatellite != satellite) {
            theme(dark, satellite)
            appliedSatellite = satellite
            appliedDark = dark
        }
        if (appliedTraffic != showTraffic) {
            traffic(showTraffic)
            appliedTraffic = showTraffic
        }
        val left = (bounds.left + 10 * frame.density).roundToInt()
        val bottom = (frame.height - bounds.bottom + 34 * frame.density).roundToInt()
        if (left != logoLeft || bottom != logoBottom) {
            logoLeft = left
            logoBottom = bottom
            logo(left, bottom)
        }
        val camera = pending
        pending = null
        val measured = if (needsProjection) projection(frame) else null
        needsProjection = false
        if (measured != null && zoomOffset == null) {
            val offset = cameraZoom() - measured.zoom
            if (offset in -3.0..4.0) {
                zoomOffset = offset
                if (!nativeGesture) moveRequested = true
            }
        }
        val actual = measured ?: camera?.let {
            frame.fromSdkCamera(Coords.sdkToMap(it.point, provider), it.zoom - (zoomOffset ?: 0.0), it.bearing)
        }
        if (actual != null) {
            displayed = actual
            if (nativeGesture && !moveRequested) gesture(actual)
        }
        if (moveRequested) {
            moveRequested = false
            // The camera enforces its lower limit even before projection samples are available.
            val offset = zoomOffset ?: 0.0
            minimumZoom = maxOf(3.0, minCameraZoom() - offset)
            val level = maxOf(frame.zoom, minimumZoom)
            val target = Coords.mapToSdk(frame.screenCenterAt(level), provider)
            move(target, (level + offset).toFloat(), frame.bearing)
        }
        return displayed ?: frame
    }

    companion object {
        fun revoke(context: Context, provider: Provider) {
            val app = context.applicationContext
            when (provider) {
                Provider.AMAP -> AmapLayer.revoke(app)
                Provider.BAIDU -> SDKInitializer.setAgreePrivacy(app, false)
                Provider.TENCENT -> TencentMapInitializer.setAgreePrivacy(app, false)
            }
        }
    }
}
