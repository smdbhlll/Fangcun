package org.fangcun.map

import android.graphics.Point as Pixel
import android.widget.FrameLayout
import com.baidu.mapapi.CoordType
import com.baidu.mapapi.RequestAuthResultListener
import com.baidu.mapapi.SDKInitializer
import com.baidu.mapapi.map.BMThemeMode
import com.baidu.mapapi.map.BaiduMap
import com.baidu.mapapi.map.BaiduMapOptions
import com.baidu.mapapi.map.MapStatus
import com.baidu.mapapi.map.MapStatusUpdateFactory
import com.baidu.mapapi.map.MapView
import com.baidu.mapapi.model.LatLng

internal class BaiduLayer(host: FrameLayout, redraw: () -> Unit, status: (String?) -> Unit) :
    VectorLayer(host, Provider.BAIDU, redraw, status), BaiduMap.OnMapStatusChangeListener {
    override lateinit var view: MapView
    private lateinit var map: BaiduMap
    private val auth = RequestAuthResultListener { code, _ ->
        onMain { report(if (code == 0) null else "请检查网络和 Android AK（$code）") }
    }

    override fun create(key: String, dark: Boolean) {
        val app = host.context.applicationContext
        SDKInitializer.setAgreePrivacy(app, true)
        SDKInitializer.setApiKey(key)
        SDKInitializer.setHttpsEnable(true)
        SDKInitializer.addAuthResultListener(auth)
        SDKInitializer.initialize(app)
        SDKInitializer.setCoordType(CoordType.BD09LL)
        val options = BaiduMapOptions().zoomControlsEnabled(false).scaleControlEnabled(false)
            .compassEnabled(false).rotateGesturesEnabled(false).overlookingGesturesEnabled(false)
        view = MapView(host.context, options)
        map = checkNotNull(view.map)
        map.setOnMapStatusChangeListener(this)
        map.setOnMapTileLoadedCallback { onMain { ready() } }
    }

    override fun onResume() = view.onResume()
    override fun onPause() = view.onPause()
    override fun destroy() {
        SDKInitializer.removeAuthResultListener(auth)
        if (::view.isInitialized) view.onDestroy()
    }
    override fun clearCache(done: (Boolean) -> Unit) {
        map.cleanCache(BaiduMap.MAP_TYPE_NORMAL)
        map.cleanCache(BaiduMap.MAP_TYPE_SATELLITE)
        done(true)
    }
    override fun traffic(enabled: Boolean) { map.setTrafficEnabled(enabled) }
    override fun theme(dark: Boolean, satellite: Boolean) {
        map.mapType = if (satellite) BaiduMap.MAP_TYPE_SATELLITE else BaiduMap.MAP_TYPE_NORMAL
        map.setMapThemeMode(if (dark && !satellite) BMThemeMode.MapThemeModeDark else BMThemeMode.MapThemeModeDefault)
    }
    override fun logo(left: Int, bottom: Int) = view.setPadding(left, 0, 0, bottom)
    override fun move(point: Point, zoom: Float, bearing: Float) {
        val next = MapStatus.Builder().target(LatLng(point.lat, point.lon)).zoom(zoom)
            .rotate(bearing).overlook(0f).build()
        map.setMapStatus(MapStatusUpdateFactory.newMapStatus(next))
    }
    override fun sample(pixel: Pixel) = map.projection?.fromScreenLocation(pixel)?.let { Point(it.latitude, it.longitude) }
    override fun minCameraZoom() = maxOf(BaiduMap.REAL_MIN_ZOOM_LEVEL, map.minZoomLevel)
    override fun cameraZoom() = map.mapStatus.zoom
    private fun update(position: MapStatus, finished: Boolean) = with(position) {
        cameraChanged(Point(target.latitude, target.longitude), zoom, rotate, finished)
    }
    override fun onMapStatusChangeStart(position: MapStatus) = Unit
    override fun onMapStatusChangeStart(position: MapStatus, reason: Int) = Unit
    override fun onMapStatusChange(position: MapStatus) = update(position, false)
    override fun onMapStatusChangeFinish(position: MapStatus) = update(position, true)
}
