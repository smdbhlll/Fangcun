package org.fangcun.map

import android.graphics.Point as Pixel
import android.widget.FrameLayout
import com.tencent.tencentmap.mapsdk.maps.CameraUpdateFactory
import com.tencent.tencentmap.mapsdk.maps.MapView
import com.tencent.tencentmap.mapsdk.maps.TencentMap
import com.tencent.tencentmap.mapsdk.maps.TencentMapInitializer
import com.tencent.tencentmap.mapsdk.maps.TencentMapOptions
import com.tencent.tencentmap.mapsdk.maps.model.CameraPosition
import com.tencent.tencentmap.mapsdk.maps.model.LatLng
import com.tencent.tencentmap.mapsdk.maps.model.MapViewType

internal class TencentLayer(host: FrameLayout, redraw: () -> Unit, status: (String?) -> Unit) :
    VectorLayer(host, Provider.TENCENT, redraw, status), TencentMap.OnCameraChangeListener {
    override lateinit var view: MapView
    private lateinit var map: TencentMap
    override val initialized get() = ::map.isInitialized

    override fun create(key: String, dark: Boolean) {
        TencentMapInitializer.setAgreePrivacy(host.context.applicationContext, true)
        TencentMapInitializer.start(host.context.applicationContext)
        val options = TencentMapOptions().setMapKey(key).setForceHttps(true)
            .setMapViewType(MapViewType.SurfaceView)
            .setGetMapAsync { result -> onMain { attach(result) } }
            .setOnAuthCallback(object : TencentMap.OnAuthResultCallback {
                override fun onAuthFail(code: Int, message: String?) = onMain {
                    report("请检查网络和地图 SDK Key（$code）")
                }
                override fun onAuthSuccess() = onMain { report(null) }
            })
        view = MapView(host.context, options)
    }

    private fun attach(result: TencentMap?) {
        if (initialized) return
        if (result == null) {
            report("地图初始化失败，请检查网络和地图 SDK Key")
            return
        }
        map = result
        map.uiSettings.apply {
            setScaleViewEnabled(false)
            setCompassEnabled(false)
            setRotateGesturesEnabled(false)
            setTiltGesturesEnabled(false)
        }
        map.setOnCameraChangeListener(this)
        map.addOnMapLoadedCallback { onMain { ready() } }
        resetLogo()
    }

    override fun onResume() {
        view.onStart()
        view.onResume()
    }
    override fun onPause() {
        view.onPause()
        view.onStop()
    }
    override fun destroy() { if (::view.isInitialized) view.onDestroy() }
    override fun clearCache(done: (Boolean) -> Unit) {
        if (!initialized) return done(false)
        map.clearCache()
        done(true)
    }
    override fun traffic(enabled: Boolean) { map.setTrafficEnabled(enabled) }
    override fun theme(dark: Boolean, satellite: Boolean) {
        map.mapType = when {
            satellite -> TencentMap.MAP_TYPE_SATELLITE
            dark -> TencentMap.MAP_TYPE_DARK
            else -> TencentMap.MAP_TYPE_NORMAL
        }
    }
    override fun logo(left: Int, bottom: Int) {
        map.uiSettings.setLogoPositionWithMargin(TencentMapOptions.LOGO_POSITION_BOTTOM_LEFT, 0, bottom, left, 0)
    }
    override fun move(point: Point, zoom: Float, bearing: Float) {
        val position = CameraPosition.builder().target(LatLng(point.lat, point.lon)).zoom(zoom)
            .bearing(bearing).tilt(0f).build()
        map.moveCamera(CameraUpdateFactory.newCameraPosition(position))
    }
    override fun sample(pixel: Pixel) = map.projection?.fromScreenLocation(pixel)?.let { Point(it.latitude, it.longitude) }
    override fun minCameraZoom() = map.minZoomLevel
    override fun cameraZoom() = map.cameraPosition.zoom
    private fun update(position: CameraPosition, finished: Boolean) = with(position) {
        cameraChanged(Point(target.latitude, target.longitude), zoom, bearing, finished)
    }
    override fun onCameraChange(position: CameraPosition) = update(position, false)
    override fun onCameraChangeFinished(position: CameraPosition) = update(position, true)
}
