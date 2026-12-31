package org.fangcun.map

import android.content.Context
import android.graphics.Point as Pixel
import android.widget.FrameLayout
import com.amap.api.maps.AMap
import com.amap.api.maps.AMapOptions
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import com.amap.api.services.core.ServiceSettings

internal class AmapLayer(host: FrameLayout, redraw: () -> Unit, status: (String?) -> Unit) :
    VectorLayer(host, Provider.AMAP, redraw, status), AMap.OnCameraChangeListener {
    override lateinit var view: MapView
    private lateinit var map: AMap
    private var failures = 0
    private var receivedTileResult = false

    override fun create(key: String, dark: Boolean) {
        val context = host.context.applicationContext
        MapsInitializer.updatePrivacyShow(context, true, true)
        MapsInitializer.updatePrivacyAgree(context, true)
        MapsInitializer.setApiKey(key)
        MapsInitializer.setProtocol(MapsInitializer.HTTPS)
        MapsInitializer.initialize(context)
        val options = AMapOptions().mapType(mapType(dark)).zoomControlsEnabled(false)
            .compassEnabled(false).tiltGesturesEnabled(false).rotateGesturesEnabled(false)
        view = MapView(host.context, options)
        view.onCreate(null)
        map = checkNotNull(view.map)
        map.setOnCameraChangeListener(this)
        map.setOnMapLoadedListener {
            onMain {
                configureControls()
                if (failures == 0) ready()
            }
        }
        map.setTileLoadCallback { success, _, _ ->
            onMain {
                if (!receivedTileResult) {
                    receivedTileResult = true
                    configureControls()
                }
                if (success) {
                    failures = 0
                    ready()
                    report(null)
                } else if (++failures == 3) report("部分图块加载失败，请检查网络和 Android Key")
            }
        }
    }

    // The SDK creates its controls asynchronously, including when the first tiles fail offline.
    private fun configureControls() {
        map.uiSettings.apply {
            isZoomControlsEnabled = false
            isScaleControlsEnabled = false
            isCompassEnabled = false
            isRotateGesturesEnabled = false
            isTiltGesturesEnabled = false
        }
        resetLogo()
    }

    override fun onResume() {
        view.onResume()
        configureControls()
    }
    override fun onPause() = view.onPause()
    override fun destroy() { if (::view.isInitialized) view.onDestroy() }
    override fun lowMemory() = view.onLowMemory()
    override fun clearCache(done: (Boolean) -> Unit) {
        map.removecache { success -> onMain { done(success) } }
    }

    private fun mapType(dark: Boolean) = if (dark) AMap.MAP_TYPE_NIGHT else AMap.MAP_TYPE_NORMAL
    override fun traffic(enabled: Boolean) { map.setTrafficEnabled(enabled) }
    override fun theme(dark: Boolean, satellite: Boolean) {
        map.mapType = if (satellite) AMap.MAP_TYPE_SATELLITE else mapType(dark)
    }
    override fun logo(left: Int, bottom: Int) {
        map.uiSettings.setLogoLeftMargin(left)
        map.uiSettings.setLogoBottomMargin(bottom)
    }

    override fun move(point: Point, zoom: Float, bearing: Float) {
        val position = CameraPosition(LatLng(point.lat, point.lon), zoom, 0f, bearing)
        map.moveCamera(CameraUpdateFactory.newCameraPosition(position))
    }
    override fun sample(pixel: Pixel) = map.projection?.fromScreenLocation(pixel)?.let { Point(it.latitude, it.longitude) }
    override fun minCameraZoom() = map.minZoomLevel
    override fun cameraZoom() = map.cameraPosition.zoom
    private fun update(position: CameraPosition, finished: Boolean) = with(position) {
        cameraChanged(Point(target.latitude, target.longitude), zoom, bearing, finished)
    }
    override fun onCameraChange(position: CameraPosition) = update(position, false)
    override fun onCameraChangeFinish(position: CameraPosition) = update(position, true)

    companion object {
        fun revoke(context: Context) {
            MapsInitializer.updatePrivacyAgree(context, false)
            ServiceSettings.updatePrivacyAgree(context, false)
        }
    }
}
