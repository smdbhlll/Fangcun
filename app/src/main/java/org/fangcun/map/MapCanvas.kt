package org.fangcun.map

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region as ScreenRegion
import android.graphics.Typeface
import android.net.Uri
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.OverScroller
import java.util.concurrent.Executor
import kotlin.math.*

class MapCanvas(context: Context, private val store: Storage, private val worker: Executor) : View(context) {
    val vectorHost = FrameLayout(context)
    var center = Point(39.9042, 116.4074)
        private set
    var zoom = 12.5
        private set
    var onPick: (Place) -> Unit = {}
    var onPickRoute: (Int) -> Unit = {}
    var onTap: (Point) -> Unit = {}
    var onMove: () -> Unit = {}
    var onPan: () -> Unit = {}
    var onBearingChanged: (Float) -> Unit = {}
    var following: () -> Boolean = { false }
    var stalePosition = false
    private var routeCentered = false
    private val zoomAnchor get() = when {
        following() -> current
        routeCentered -> center
        else -> null
    }
    var onMapStatus: (String?) -> Unit = {}
    var measuring = false
    var picking = false
    var showTraffic = false
    var satellite = false
    var terrain = false
        get() = field && !offline
    var showParked = true
    var showFavoriteNames = true
    var road: RoadTracker? = null
    private var cityLayer: CityLayer? = null
    internal var cityGraph: CityGraph? = null
        set(value) {
            if (field === value) return
            field = value
            cityLayer?.close()
            cityLayer = value?.let { CityLayer(it, ::postInvalidateOnAnimation) }
            invalidate()
        }
    internal var walkArea: WalkArea? = null
    internal var stationStep: StationStep? = null
    var destinationRadius = 0
    var radiusCenter: Point? = null

    private var dp = resources.displayMetrics.density
    private val insets = Rect()
    private val bounds = RectF()
    private val copyright = RectF()
    private val hitTargets = ArrayList<Pair<RectF, Place>>()
    private val routePillHits = ArrayList<Pair<RectF, Int>>()
    private val occupied = ArrayList<RectF>()
    private var covered = emptyList<RectF>()
    private val primaryLabels = ArrayList<MapStop>()
    private val otherLabels = ArrayList<MapStop>()
    private val busLabels = ArrayList<MapStop>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
    }
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private var dash = DashPathEffect(floatArrayOf(5 * dp, 7 * dp), 0f)
    private val pin = Path().apply {
        moveTo(0f, 0f)
        cubicTo(-3f, -6f, -12f, -12f, -12f, -20f)
        cubicTo(-12f, -36f, 12f, -36f, 12f, -20f)
        cubicTo(12f, -12f, 3f, -6f, 0f, 0f)
        close()
    }
    private val markerPaths = markerIcons.associateWith { androidx.core.graphics.PathParser.createPathFromPathData(it.path) }
    private var offline = false
    private var tilesEnabled = false
    private var linesEnabled = true
    private val showTiles get() = tilesEnabled && !offline
    private val showLines get() = linesEnabled || !showTiles
    private var dense = true
    private var palette = MapPalette(false)
    private val dark get() = palette.dark
    @Volatile private var closed = false
    private var networkVersion = 0
    private var network = MapNetwork(emptyList(), emptyList(), emptyList())
    private var current: Point? = null
    private var heading: Float? = null
    private var bearing = 0f
    private var accuracy: Float? = null
    private var selected: Place? = null
    private var favorites = emptyList<Place>()
    var stationGates: List<Gate> = emptyList()
    private var journey: Journey? = null
    private var route = emptyList<MapLine>()
    private var altPlans = emptyList<Pair<Int, Journey>>()
    private var altRoutes = emptyList<Pair<Int, List<MapLine>>>()
    private var measure = emptyList<Point>()
    private var cameraAnimator: ValueAnimator? = null
    private val tileCache = MapTiles(context, ::refreshTiles)
    private var online: ProviderMap? = null
    private var provider: Provider? = null
    private var vectorSelected = false
    private var vector: VectorLayer? = null
    private var vulkan: VulkanLayer? = null
    private var vulkanFailed = false
    private var vectorTouch = false
    private var multiTouch = false
    private val settled = Runnable { if (!closed) onMove() }
    private var vectorRequest = 0
    private var vectorLoading = false
    private var resumed = false
    private var coveredByPanel = false
    private var keyRevision = -1
    private val minimumZoom get() = online?.let { MapWindow.minimumZoom(it.provider, width, height, dp) }
        ?: vector?.minimumZoom ?: 3.0
    private val retryTiles = Runnable {
        tileCache.retry()
        invalidate()
    }
    private var pendingFit: List<Point>? = null
    private val frame get() = MapFrame(center, zoom, width, height, bounds.centerX(), bounds.centerY(), dp, bearing, provider)
    private val paper get() = palette.paper
    private val ink get() = palette.ink
    private val muted get() = palette.muted
    private val halo get() = palette.halo

    init {
        contentDescription = "地图，双指缩放，长按选点"
        isClickable = true
        isFocusable = true
    }

    fun move(p: Point, z: Double, animate: Boolean = false) {
        pendingFit = null
        scroller.forceFinished(true)
        cancelAnimation()
        val targetZoom = z.coerceIn(minimumZoom, 19.0)
        if (animate && !bounds.isEmpty && !vectorTouch && abs(targetZoom - zoom) <= 4.0 &&
            center.distanceTo(p) < 50_000) {
            animateTo(p, targetZoom)
            return
        }
        updateCamera(p, targetZoom)
        finishMove()
    }

    private fun cancelAnimation() {
        cameraAnimator?.cancel()
        cameraAnimator = null
    }

    private fun animateTo(target: Point, targetZoom: Double) {
        cancelAnimation()
        val startX = center.worldX()
        val startY = center.worldY()
        val startZ = zoom
        val endX = target.worldX()
        val endY = target.worldY()
        val dx = when {
            endX - startX > 0.5 -> endX - startX - 1.0
            endX - startX < -0.5 -> endX - startX + 1.0
            else -> endX - startX
        }
        val dy = endY - startY
        val dz = targetZoom - startZ
        if (abs(dx) < 1e-9 && abs(dy) < 1e-9 && abs(dz) < 1e-4) {
            updateCamera(target, targetZoom)
            finishMove()
            return
        }
        var cancelled = false
        cameraAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                updateCamera(worldPoint(startX + dx * f, startY + dy * f), startZ + dz * f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cameraAnimator === animation) cameraAnimator = null
                    if (!cancelled && !closed) finishMove()
                }
            })
            start()
        }
    }

    fun zoomBy(delta: Double) = move(zoomAnchor ?: center, zoom + delta, animate = true)

    fun syncProvider(coveredByPanel: Boolean, offline: Boolean = false) {
        this.coveredByPanel = coveredByPanel
        if (coveredByPanel) online?.pause()
        val selected = if (offline) null else store.provider
        val useVector = !offline && store.vectorEnabled
        if (this.offline == offline && provider == selected && vectorSelected == useVector && keyRevision == store.mapKeyRevision) return
        this.offline = offline
        keyRevision = store.mapKeyRevision
        provider = selected
        vectorSelected = useVector
        vectorRequest++
        vector?.close()
        vector = null
        online?.close()
        removeCallbacks(retryTiles)
        tileCache.show(emptySet())
        hitTargets.clear()
        copyright.setEmpty()
        online = selected?.takeUnless { useVector }?.let { ProviderMap(it, store, { invalidate() }, onMapStatus) }
        val label = (selected?.label ?: "内置") + if (useVector) "矢量" else ""
        contentDescription = label + "地图，双指缩放，长按选点"
        zoom = zoom.coerceAtLeast(minimumZoom)
        onMapStatus(null)
        syncVulkan()
        if (useVector) loadVector()
        projectRoute()
        invalidate()
    }

    private fun loadVector() {
        val selected = provider ?: return
        val request = ++vectorRequest
        vectorLoading = true
        worker.execute {
            val key = runCatching { store.androidKey(selected) }.getOrNull()
            post {
                if (closed || request != vectorRequest) return@post
                vectorLoading = false
                if (key == null) {
                    onMapStatus("请在设置中重新填写 Android 密钥")
                    return@post
                }
                var layer: VectorLayer? = null
                runCatching {
                    layer = when (selected) {
                        Provider.AMAP -> AmapLayer(vectorHost, ::postInvalidateOnAnimation, onMapStatus)
                        Provider.BAIDU -> BaiduLayer(vectorHost, ::postInvalidateOnAnimation, onMapStatus)
                        Provider.TENCENT -> TencentLayer(vectorHost, ::postInvalidateOnAnimation, onMapStatus)
                    }
                    layer.open(key, dark)
                    if (resumed) layer.resume()
                    vector = layer
                }.onFailure {
                    runCatching { layer?.close() }
                    onMapStatus("矢量地图初始化失败，请检查 Android 密钥和设备支持")
                }
                invalidate()
            }
        }
    }

    fun retryMap() {
        if (vectorSelected) {
            vector?.close()
            vector = null
            onMapStatus(null)
            loadVector()
        } else online?.retry()
    }

    private fun syncVulkan() {
        if (closed || !resumed || provider != null || vulkanFailed || !isHardwareAccelerated) {
            vulkan?.let {
                vectorHost.removeView(it)
                invalidate()
            }
            vulkan = null
        } else if (vulkan == null) {
            val layer = VulkanLayer(context, ::invalidate) {
                vulkanFailed = true
                syncVulkan()
                invalidate()
            }
            vulkan = layer
            vectorHost.addView(layer)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncVulkan()
    }

    fun resume() {
        resumed = true
        syncVulkan()
        vector?.resume()
    }

    fun pause() {
        vectorTouch = false
        resumed = false
        syncVulkan()
        vector?.pause()
    }

    fun lowMemory() {
        cityLayer?.clear()
        vector?.lowMemory()
    }

    fun clearVectorCache(done: (Boolean) -> Unit) {
        val layer = vector ?: return done(false)
        runCatching { layer.clearCache(done) }.onFailure { done(false) }
    }

    /** Device azimuth is absolute. A locked map remains north-up while the arrow turns. */
    fun orientation(heading: Float?, follow: Boolean, accuracy: Float?) {
        val angle = heading?.takeIf { it.isFinite() }
        val radius = accuracy?.takeIf { it.isFinite() && it > 0 }
        val camera = when {
            !follow || angle == null -> 0f
            vectorTouch -> bearing
            else -> angle
        }
        if (this.heading == angle && this.accuracy == radius && bearing == camera) return
        this.heading = angle
        this.accuracy = radius
        val bearingChanged = bearing != camera
        if (bearingChanged) vector?.requestMove()
        bearing = camera
        if (bearingChanged) onBearingChanged(camera)
        postInvalidateOnAnimation()
    }

    fun fit(points: List<Point>) {
        if (points.isEmpty()) return
        if (bounds.isEmpty) {
            pendingFit = points.toList()
            return
        }
        routeCentered = true
        val c = cos(Math.toRadians(bearing.toDouble()))
        val s = sin(Math.toRadians(bearing.toDouble()))
        var left = Double.POSITIVE_INFINITY
        var top = Double.POSITIVE_INFINITY
        var right = Double.NEGATIVE_INFINITY
        var bottom = Double.NEGATIVE_INFINITY
        for (original in points) {
            val point = Coords.project(original, provider)
            val wx = point.worldX()
            val wy = point.worldY()
            val x = wx * c + wy * s
            val y = wy * c - wx * s
            left = min(left, x)
            right = max(right, x)
            top = min(top, y)
            bottom = max(bottom, y)
        }
        val w = (bounds.width() - 72 * dp).coerceAtLeast(bounds.width() / 3)
        val h = (bounds.height() - 96 * dp).coerceAtLeast(bounds.height() / 3)
        val z = log2(min(w / (right - left), h / (bottom - top)) / (256 * dp))
        val x = (left + right) / 2
        val y = (top + bottom) / 2
        move(Coords.unproject(worldPoint(x * c - y * s, x * s + y * c), provider), z.coerceAtMost(17.0))
    }

    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (insets.left == left && insets.top == top && insets.right == right && insets.bottom == bottom) return
        insets.set(left, top, right, bottom)
        updateBounds()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        zoom = zoom.coerceAtLeast(minimumZoom)
        updateBounds()
    }

    private fun updateBounds() {
        vector?.requestMove()
        bounds.set(insets.left.toFloat(), insets.top.toFloat(), (width - insets.right).toFloat(),
            (height - insets.bottom).toFloat())
        if (!bounds.isEmpty) pendingFit?.let(::fit)
        invalidate()
    }

    fun setNetwork(lines: List<Leg>, stations: List<Place>, cities: List<Place> = emptyList()) {
        val version = ++networkVersion
        // Project and index large city datasets away from the UI thread.
        kotlin.concurrent.thread(name = "Fangcun-stations") {
            val result = MapNetwork(lines, stations, cities)
            post {
                if (!closed && networkVersion == version) {
                    network = result
                    invalidate()
                }
            }
        }
    }

    fun overlays(
        current: Point?, selected: Place?, favorites: List<Place>, journey: Journey?,
        measure: List<Point>, alternatives: List<Pair<Int, Journey>> = emptyList()
    ) {
        this.current = current
        this.selected = selected
        this.favorites = favorites.toList()
        this.measure = measure.toList()
        val altChanged = this.altPlans.size != alternatives.size ||
            this.altPlans.zip(alternatives).any { (a, b) -> a.first != b.first || a.second !== b.second }
        if (this.journey !== journey || altChanged) {
            if (this.journey !== journey) routeCentered = false
            this.journey = journey
            this.altPlans = alternatives.toList()
            projectRoute()
        }
        invalidate()
    }

    private fun projectRoute() {
        route = journey?.legs.orEmpty().filter { it.path.isNotEmpty() }.map { MapLine(it, provider) }
        altRoutes = altPlans.map { (idx, plan) ->
            idx to plan.legs.filter { it.path.isNotEmpty() }.map { MapLine(it, provider) }
        }
    }

    fun style(tiles: Boolean, lines: Boolean, dense: Boolean, dark: Boolean, cacheMb: Int) {
        if (dp != resources.displayMetrics.density) {
            dp = resources.displayMetrics.density
            dash = DashPathEffect(floatArrayOf(5 * dp, 7 * dp), 0f)
        }
        tilesEnabled = tiles
        linesEnabled = lines
        this.dense = dense
        if (palette.dark != dark) palette = MapPalette(dark)
        tileCache.setLimit(cacheMb)
        if (!tiles) tileCache.show(emptySet())
        invalidate()
    }

    fun clearCache(after: () -> Unit = {}) {
        tileCache.clear { post { if (!closed) after() } }
    }
    fun cachedBytes() = tileCache.bytes

    fun close() {
        closed = true
        cancelAnimation()
        syncVulkan()
        removeCallbacks(settled)
        removeCallbacks(retryTiles)
        online?.close()
        vector?.close()
        vector = null
        tileCache.close()
        cityLayer?.close()
        scroller.forceFinished(true)
    }

    private fun refreshTiles(delay: Long) {
        if (closed) return
        if (delay == 0L) postInvalidateOnAnimation() else {
            removeCallbacks(retryTiles)
            postDelayed(retryTiles, delay)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            tileCache.show(emptySet())
            cityLayer?.show(emptySet())
            online?.pause()
        } else invalidate()
    }

    // Follow mode keeps the position centered. Free browsing zooms about the gesture focus.
    private var moving = false
    private val scroller = OverScroller(context)
    private var lastX = 0
    private var lastY = 0

    private fun updateCamera(point: Point, z: Double) {
        if (!point.lon.isFinite() || !point.lat.isFinite() || !z.isFinite()) return
        vector?.requestMove()
        if (!moving) tileCache.show(emptySet())
        moving = true
        center = worldPoint(point.worldX(), point.worldY())
        zoom = z.coerceIn(minimumZoom, 19.0)
        postInvalidateOnAnimation()
    }

    private fun finishMove() {
        if (!moving) return
        moving = false
        invalidate()
        onMove()
    }

    private fun pan(dx: Float, dy: Float) {
        val view = frame
        updateCamera(view.point(view.originX + dx, view.originY + dy), zoom)
    }

    private fun zoomAt(x: Float, y: Float, delta: Double) {
        val view = frame
        val newZoom = (zoom + delta).coerceIn(minimumZoom, 19.0)
        if (newZoom == zoom) return
        zoomAnchor?.let {
            updateCamera(it, newZoom)
            return
        }
        val ratio = 2.0.pow(zoom - newZoom).toFloat()
        val point = view.point(x + (view.originX - x) * ratio, y + (view.originY - y) * ratio)
        updateCamera(point, newZoom)
    }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(detector.focusX, detector.focusY, log2(detector.scaleFactor.toDouble()))
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var panning = false
        private var downPoint = center
        private var downPlace: Place? = null

        override fun onDown(e: MotionEvent): Boolean {
            // A turn while waiting for a long press or double-tap must not move the target.
            panning = false
            downPoint = (vector?.displayed ?: vulkan?.displayed?.view ?: frame).point(e.x, e.y)
            downPlace = hitTargets.lastOrNull { it.first.contains(e.x, e.y) }?.second
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (multiTouch) return true
            if (!panning) {
                panning = true
                routeCentered = false
                onPan()
            }
            if (!vectorTouch) pan(distanceX, distanceY)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (vectorTouch || multiTouch || !panning) return false
            lastX = 0
            lastY = 0
            scroller.fling(0, 0, -velocityX.toInt(), -velocityY.toInt(),
                Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!vectorTouch) {
                val view = frame
                val newZoom = (zoom + 1.0).coerceIn(minimumZoom, 19.0)
                if (newZoom != zoom) {
                    val target = zoomAnchor ?: run {
                        val ratio = 2.0.pow(zoom - newZoom).toFloat()
                        view.point(e.x + (view.originX - e.x) * ratio, e.y + (view.originY - e.y) * ratio)
                    }
                    animateTo(target, newZoom)
                }
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (closed || moving || measuring) return
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onPick(Place("地图选点", downPoint))
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (closed) return false
            performClick()
            val tap = downPoint
            when {
                measuring -> onTap(tap)
                copyright.contains(e.x, e.y) -> {
                    val url = Uri.parse(when (provider) {
                        Provider.AMAP -> "https://lbs.amap.com/"
                        Provider.BAIDU -> "https://lbsyun.baidu.com/"
                        Provider.TENCENT -> "https://lbs.qq.com/"
                        null -> if (terrain) "https://opentopomap.org/about" else "https://www.openstreetmap.org/copyright"
                    })
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                else -> {
                    val routeIdx = routePillHits.lastOrNull { it.first.contains(e.x, e.y) }?.second
                    if (routeIdx != null) {
                        onPickRoute(routeIdx)
                    } else {
                        val place = downPlace
                        if (place != null) onPick(place) else onTap(tap)
                    }
                }
            }
            return true
        }
    })

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Choose a single camera owner for the entire gesture, including the last finger up.
            cancelAnimation()
            multiTouch = false
            vectorTouch = vector != null && zoomAnchor == null
            parent?.requestDisallowInterceptTouchEvent(true)
            scroller.forceFinished(true)
            finishMove()
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) multiTouch = true
        gestures.onTouchEvent(event)
        if (vectorTouch) vector?.touch(event) else scale.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            vectorTouch = false
            parent?.requestDisallowInterceptTouchEvent(false)
            if (scroller.isFinished) finishMove()
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        zoomAt(event.x, event.y, event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 0.5)
        finishMove()
        return true
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        pan((scroller.currX - lastX).toFloat(), (scroller.currY - lastY).toFloat())
        lastX = scroller.currX
        lastY = scroller.currY
        if (scroller.isFinished) finishMove()
    }

    private fun acceptGesture(actual: MapFrame) {
        if (zoomAnchor != null) return
        center = actual.point(bounds.centerX(), bounds.centerY())
        zoom = actual.zoom
        removeCallbacks(settled)
        postDelayed(settled, 120)
    }

    override fun onDraw(canvas: Canvas) {
        if (closed || bounds.isEmpty) {
            if (vector == null) canvas.drawColor(paper)
            return
        }
        hitTargets.clear()
        routePillHits.clear()
        occupied.clear()
        primaryLabels.clear()
        otherLabels.clear()
        busLabels.clear()
        val camera = frame
        val city = cityLayer?.takeIf { provider == null && !showTiles && camera.zoom >= 9.2 }
        if (city == null) cityLayer?.show(emptySet())
        val local = walkArea?.takeIf {
            provider == null && !showTiles && camera.zoom >= 12 && areaVisible(camera, it)
        }
        val direct = journey?.walkSource == WalkSource.DIRECT && road != null && current != null
        val canvasRoute = local != null || direct
        val pending = vulkan?.whileRendering
        val requested = if (provider == null && pending == null) {
            val tiles = if (showTiles || city != null) visibleTiles(camera, city) else TileBatch()
            MapScene(camera, tiles, network, if (canvasRoute) emptyList() else route, palette,
                showTiles, showLines, dense, journey?.mode?.vehicle == true, road)
        } else null
        val presented = pending ?: requested?.let { vulkan?.submit(it) }
        val scene = presented ?: requested
        covered = scene?.covered.orEmpty()
        val view = scene?.view ?: vector?.sync(camera, bounds, dark, satellite, showTraffic, ::acceptGesture) ?: camera
        // The SDK pixel scale becomes available during the first sync after layout.
        vector?.let { zoom = maxOf(zoom, it.minimumZoom) }
        val source = online
        if (presented == null && vector == null) canvas.drawColor(paper)
        if (presented == null && !vectorSelected) {
            canvas.save()
            canvas.rotate(-view.bearing, view.originX, view.originY)
            drawGrid(canvas, view)
            if (scene != null) drawTiles(canvas, scene)
            if (source != null) {
                tilePaint.colorFilter = if (dark) NIGHT else null
                source.draw(canvas, tilePaint, view, !coveredByPanel && !moving && isShown && windowVisibility == VISIBLE)
            }
            canvas.restore()
        }
        val locked = following() && current != null
        val markerX = if (locked) bounds.centerX() else current?.let(view::x) ?: 0f
        val markerY = if (locked) bounds.centerY() else current?.let(view::y) ?: 0f
        current?.let { point ->
            val x = markerX
            val y = markerY
            val reserve = dp * if (heading == null) 9f else 21f
            occupied.add(RectF(x - reserve, y - reserve, x + reserve, y + reserve))
            if (!stalePosition) drawAccuracy(canvas, view, point, x, y)
        }
        if (local != null) drawWalkArea(canvas, view, local)
        if (scene?.showNetwork == true) {
            // Keep local transit visible in missing tiles even when the transit layer is off.
            canvas.save()
            if (covered.isNotEmpty()) {
                canvas.rotate(-view.bearing, view.originX, view.originY)
                for (rect in covered) canvas.clipOutRect(rect)
                canvas.rotate(view.bearing, view.originX, view.originY)
            }
            drawNetwork(canvas, scene, presented != null)
            canvas.restore()
        }
        if (destinationRadius > 0) radiusCenter?.let {
            rangeCircle(canvas, view, it, destinationRadius, 0xffd45a37.toInt())
        }
        if (direct) drawDirect(canvas, view, current!!, road!!.goal)
        else drawRoute(canvas, view, presented != null && !canvasRoute)
        for (gate in stationGates) drawGate(canvas, view, gate)
        for (stop in primaryLabels) label(canvas, view, stop.place, view.x(stop.x, stop.y), view.y(stop.x, stop.y), true)
        for (stop in otherLabels) label(canvas, view, stop.place, view.x(stop.x, stop.y), view.y(stop.x, stop.y), false)
        for (stop in busLabels) label(canvas, view, stop.place, view.x(stop.x, stop.y), view.y(stop.x, stop.y), false)
        if (scene != null && scene.tiles.images.any { it.streets.isNotEmpty() }) drawStreetNames(canvas, scene)
        drawMarkers(canvas, view)
        if (current != null) locationDot(canvas, markerX, markerY, view.bearing)
        if (source?.awaitingFirstImage == true || (vectorSelected && vectorLoading)) {
            paint.textSize = dp * 14
            paint.typeface = Typeface.DEFAULT
            text(canvas, "正在加载${provider?.label}地图…", view.originX, view.originY + 54 * dp, muted)
        }
        drawScale(canvas, view)
    }

    private fun drawGrid(canvas: Canvas, view: MapFrame) {
        val step = (view.size / 2.0.pow(floor(zoom) + 2)).toFloat()
        val left = view.tileX(view.left)
        val right = view.tileX(view.right)
        val top = view.tileY(view.top)
        val bottom = view.tileY(view.bottom)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp * 0.75f
        paint.color = palette.grid
        var x = view.tileX(view.left - view.left % (step / view.size))
        while (x < right) {
            canvas.drawLine(x, top, x, bottom, paint)
            x += step
        }
        var y = view.tileY(view.top - view.top % (step / view.size))
        while (y < bottom) {
            canvas.drawLine(left, y, right, y, paint)
            y += step
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawTiles(canvas: Canvas, scene: MapScene) {
        tilePaint.colorFilter = when {
            dark && scene.transit -> NIGHT_TRANSIT
            dark -> NIGHT
            scene.transit -> DAY_TRANSIT
            else -> null
        }
        for ((bitmap, crop, out) in scene.tiles.images) canvas.drawBitmap(bitmap, crop, out, tilePaint)
    }

    private fun visibleTiles(view: MapFrame, city: CityLayer?): TileBatch {
        val z = if (terrain && city == null) minOf(17, view.streetLevel()) else view.streetLevel()
        val n = 1 shl z
        val edge = view.size / n
        // Insets move the camera for the floating controls. Their rounded edges and
        // margins still reveal the map all the way to the edges of the actual view.
        val x0 = floor(view.left * n).toInt()
        val x1 = ceil(view.right * n).toInt() - 1
        val y0 = floor(view.top * n).toInt().coerceAtLeast(0)
        val y1 = ceil(view.bottom * n).toInt().coerceAtMost(n) - 1
        val wanted = ArrayList<Tile>()
        val batch = TileBatch()
        val halfEdge = (edge / 2).toFloat()
        for (y in y0..y1) for (x in x0..x1) {
            val tx = view.tileX(x.toDouble() / n)
            val ty = view.tileY(y.toDouble() / n)
            if (!view.tileIntersects(tx + halfEdge, ty + halfEdge, halfEdge,
                    width / 2f, height / 2f, width / 2f, height / 2f)) continue
            val tile = Tile(z, Math.floorMod(x, n), y, terrain)
            wanted.add(tile)
            // A cached parent prevents flicker during zoom. Never fetch an extra zoom level.
            for (level in 0..2) {
                val key = if (level == 0) tile else tile.parent(level)
                val local = city?.get(key)
                if (local != null && local.bitmap == null) break
                val bitmap = (if (city == null) tileCache[key] else local?.bitmap) ?: continue
                val size = bitmap.width shr level
                val mask = (1 shl level) - 1
                val px = (tile.x and mask) * size
                val py = (y and mask) * size
                val out = RectF(round(tx), round(ty), round(tx + edge).toFloat(), round(ty + edge).toFloat())
                val streets = if (level == 0) local?.streets.orEmpty() else emptyList()
                batch.images.add(TileDraw(bitmap, Rect(px, py, px + size, py + size), out, streets))
                break
            }
        }
        if ((!moving || city != null) && isShown && windowVisibility == VISIBLE) {
            wanted.sortBy { abs(it.y * 2 - y0 - y1) + abs(it.x * 2 - x0 - x1) }
            if (city != null) city.show(wanted.toSet()) else tileCache.show(wanted.toSet())
        }
        batch.complete = batch.images.size == wanted.size
        return batch
    }

    private fun drawStreetNames(canvas: Canvas, scene: MapScene) {
        val view = scene.view
        val streets = hashSetOf<String>()
        // Keep the route unobstructed even between sparse navigation points.
        val corridor = ScreenRegion()
        if (route.isNotEmpty()) {
            val clip = ScreenRegion(0, 0, width, height)
            val outline = Path()
            val leg = ScreenRegion()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 12f * dp
            for (line in route) {
                if (!line.trace(path, view)) continue
                paint.getFillPath(path, outline)
                leg.setPath(outline, clip)
                corridor.op(leg, ScreenRegion.Op.UNION)
            }
            paint.style = Paint.Style.FILL
        }
        val overlap = ScreenRegion()
        val rect = RectF()
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 10.5f * dp
        val baseline = -(paint.descent() + paint.ascent()) / 2
        for (image in scene.tiles.images) for (street in image.streets) {
            if (street.name in streets) continue
            val x = view.x(street.point)
            val y = view.y(street.point)
            val halfWidth = paint.measureText(street.name) / 2 + 7 * dp
            rect.set(x - halfWidth, y - 11 * dp, x + halfWidth, y + 11 * dp)
            if (!bounds.contains(rect) || rect.bottom > bounds.bottom - 24 * dp) continue
            if (occupied.any { RectF.intersects(rect, it) }) continue
            if (!corridor.isEmpty) {
                overlap.set(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
                if (overlap.op(corridor, ScreenRegion.Op.INTERSECT)) continue
            }
            text(canvas, street.name, x, y + baseline, muted)
            streets.add(street.name)
            val target = RectF(rect)
            occupied.add(target)
            hitTargets.add(target to street)
        }
    }

    private fun drawScale(canvas: Canvas, view: MapFrame) {
        val bottom = bounds.bottom - 5 * dp
        paint.typeface = Typeface.DEFAULT
        paint.textSize = dp * 10.5f
        val right = bounds.right - 6 * dp
        var left = right
        if (!vectorSelected) {
            val text = when {
                provider != null -> "© ${provider?.label}地图"
                terrain -> "© OSM 贡献者 · SRTM · OpenTopoMap (CC BY-SA)"
                else -> "© OpenStreetMap 贡献者"
            }
            left -= paint.measureText(text) + 10 * dp
            copyright.set(left, bottom - 17 * dp, right, bottom)
            paint.color = withAlpha(halo, 220)
            canvas.drawRoundRect(copyright, 4 * dp, 4 * dp, paint)
            paint.color = ink
            canvas.drawText(text, copyright.centerX(), bottom - 4 * dp, paint)
        }

        val mpp = 40_075_016.686 * cos(Math.toRadians(center.lat)) / view.size
        val maxWidth = min(90 * dp, left - bounds.left - 20 * dp)
        if (maxWidth < 48 * dp) return
        val maxMeters = maxWidth * mpp
        val unit = 10.0.pow(floor(log10(maxMeters)))
        val meters = unit * when {
            maxMeters >= unit * 5 -> 5
            maxMeters >= unit * 2 -> 2
            else -> 1
        }
        val label = if (meters >= 1000) (meters / 1000).roundToInt().toString() + " km" else meters.roundToInt().toString() + " m"
        val x = bounds.left + 12 * dp
        val end = x + (meters / mpp).toFloat()
        val y = bottom - 3 * dp
        path.rewind()
        path.moveTo(x, y - 4 * dp)
        path.lineTo(x, y)
        path.lineTo(end, y)
        path.lineTo(end, y - 4 * dp)
        stroke(canvas, halo, 3.4f)
        stroke(canvas, ink, 1.5f)
        text(canvas, label, (x + end) / 2, y - 4 * dp, ink)
    }

    private fun stroke(canvas: Canvas, color: Int, width: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width * dp
        paint.color = color
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }

    private fun text(canvas: Canvas, name: String, x: Float, y: Float, color: Int) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3.4f * dp
        paint.color = halo
        canvas.drawText(name, x, y, paint)
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawText(name, x, y, paint)
    }

    private fun dot(canvas: Canvas, x: Float, y: Float, radius: Float, color: Int) {
        paint.color = color
        canvas.drawCircle(x, y, radius * dp, paint)
    }

    private fun drawNetwork(canvas: Canvas, scene: MapScene, gpu: Boolean) {
        val view = scene.view
        if (scene.cities) {
            for (stop in scene.network.cityStops) {
                val x = view.x(stop.x, stop.y)
                val y = view.y(stop.x, stop.y)
                if (!bounds.contains(x, y) || covered.any { it.contains(view.tileX(stop.x), view.tileY(stop.y)) }) continue
                if (label(canvas, view, stop.place, x, y, true)) {
                    dot(canvas, x, y, 5f, halo)
                    dot(canvas, x, y, 3.5f, 0xff168772.toInt())
                    target(stop.place, x, y)
                }
            }
            return
        }
        if (!gpu) {
            for (line in scene.network.lines) {
                if (!line.trace(path, view)) continue
                if (route.isEmpty()) stroke(canvas, halo, scene.weight + 1.8f)
                stroke(canvas, withAlpha(lineColor(line.leg, dark), scene.alpha), scene.weight)
            }
        }
        val minZoom = if (scene.dense) 11.15 else 12.85
        for (symbol in scene.stops) {
            val stop = symbol.stop
            val x = view.x(stop.x, stop.y)
            val y = view.y(stop.x, stop.y)
            if (!gpu) symbol.circles(halo) { radius, color -> dot(canvas, x, y, radius, color) }
            target(stop.place, x, y)
            when {
                symbol.bus -> if (view.zoom >= 14.8) busLabels.add(stop)
                stop.transfer -> primaryLabels.add(stop)
                view.zoom >= minZoom -> otherLabels.add(stop)
            }
        }
    }

    private fun target(place: Place, x: Float, y: Float) {
        val r = (if (zoom >= 13) 12 else 9) * dp
        hitTargets.add(RectF(x - r, y - r, x + r, y + r) to place)
        occupied.add(RectF(x - 4 * dp, y - 4 * dp, x + 4 * dp, y + 4 * dp))
    }

    /** Try four sides in a stable order. Reserve both dots and labels to keep transfers legible. */
    private fun label(canvas: Canvas, view: MapFrame, place: Place, x: Float, y: Float, bold: Boolean, onRoute: Boolean = false): Boolean {
        if (place.name.isBlank() || !bounds.contains(x, y)) return false
        val gap = if (onRoute) 14f else 5f
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.textSize = dp * (if (bold) 12.5f else 11.5f)
        val w = paint.measureText(place.name) / 2 + 3f * dp
        val h = paint.textSize * 0.7f
        val rect = RectF()
        for (side in 0..3) {
            val dx = when (side) {
                0 -> w + gap * dp
                1 -> -w - gap * dp
                else -> 0f
            }
            val dy = when (side) {
                2 -> -h - gap * dp
                3 -> h + gap * dp
                else -> 0f
            }
            rect.set(x + dx - w, y + dy - h, x + dx + w, y + dy + h)
            if (!bounds.contains(rect) || rect.bottom > bounds.bottom - 24 * dp) continue
            if (occupied.any { RectF.intersects(rect, it) }) continue
            if (!onRoute && covered.any {
                    view.tileIntersects(it.centerX(), it.centerY(), it.width() / 2,
                        rect.centerX(), rect.centerY(), w, h)
                }) continue
            val baseline = rect.centerY() - (paint.descent() + paint.ascent()) / 2
            text(canvas, place.name, rect.centerX(), baseline, if (bold) ink else muted)
            occupied.add(rect)
            hitTargets.add(rect to place)
            return true
        }
        return false
    }

    private fun drawGate(canvas: Canvas, view: MapFrame, gate: Gate) {
        val point = gate.point ?: return
        val x = view.x(point)
        val y = view.y(point)
        if (!bounds.contains(x, y)) return
        val place = Place(gate.name, point, detail = "地铁出入口")
        dot(canvas, x, y, 6f, halo)
        dot(canvas, x, y, 4.5f, 0xffb75e04.toInt())
        target(place, x, y)
        label(canvas, view, place, x, y, true, onRoute = true)
    }

    private fun radiusPixels(view: MapFrame, point: Point, meters: Int) =
        (meters * view.size / (40_075_016.686 * cos(Math.toRadians(point.lat)))).toFloat()

    private fun areaVisible(view: MapFrame, area: WalkArea): Boolean {
        val r = radiusPixels(view, area.center, area.radius)
        return view.x(area.center) in -r..width + r && view.y(area.center) in -r..height + r
    }

    private fun rangeCircle(canvas: Canvas, view: MapFrame, point: Point, meters: Int, color: Int) {
        val pixels = radiusPixels(view, point, meters)
        val x = view.x(point)
        val y = view.y(point)
        paint.color = withAlpha(color, 20)
        canvas.drawCircle(x, y, pixels, paint)
        paint.color = withAlpha(color, 180)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * dp
        canvas.drawCircle(x, y, pixels, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawWalkArea(canvas: Canvas, view: MapFrame, area: WalkArea) {
        rangeCircle(canvas, view, area.center, area.radius, 0xff188579.toInt())
        val named = mutableSetOf<String>()
        for (line in area.roads) {
            if (!line.trace(path, view)) continue
            val name = line.leg.title
            stroke(canvas, withAlpha(muted, if (name.isBlank()) 85 else 150), if (name.isBlank()) 1.3f else 2.5f)
            if (view.zoom < 15 || name.isBlank() || name in named) continue
            val point = line.leg.path[line.leg.path.size / 2]
            val x = view.x(point)
            val y = view.y(point)
            if (bounds.contains(x, y) && label(canvas, view, Place(name, point), x, y, false)) named.add(name)
        }
    }

    private fun drawDirect(canvas: Canvas, view: MapFrame, here: Point, goal: Point) {
        drawGuideLine(canvas, view, here, goal)
        endpoint(canvas, view, goal, "终", 0xffd44a46.toInt())
    }

    private fun drawGuideLine(canvas: Canvas, view: MapFrame, from: Point, to: Point) {
        if (from == to) return
        val x = view.x(from)
        val y = view.y(from)
        val dx = view.x(to) - x
        val dy = view.y(to) - y
        // Only tessellate dashes inside the viewport, even for a distant destination.
        var start = 0f
        var end = 1f
        fun clip(origin: Float, delta: Float, extent: Int): Boolean {
            if (delta == 0f) return origin in 0f..extent.toFloat()
            val a = -origin / delta
            val b = (extent - origin) / delta
            start = max(start, min(a, b))
            end = min(end, max(a, b))
            return start < end
        }
        if (!clip(x, dx, width) || !clip(y, dy, height)) return
        path.rewind()
        path.moveTo(x + dx * start, y + dy * start)
        path.lineTo(x + dx * end, y + dy * end)
        paint.pathEffect = dash
        stroke(canvas, halo, 6f)
        stroke(canvas, 0xff2981d6.toInt(), 3.5f)
        paint.pathEffect = null
    }

    private fun drawRoute(canvas: Canvas, view: MapFrame, gpu: Boolean) {
        if (route.isEmpty() && altRoutes.isEmpty()) return
        for ((_, altLines) in altRoutes) {
            for (line in altLines) {
                if (!line.trace(path, view)) continue
                val dashed = line.leg.mode == Mode.WALK
                val weight = if (dashed) 3.2f else 4.5f
                stroke(canvas, withAlpha(halo, 175), weight + 2.8f)
                if (dashed) paint.pathEffect = dash
                stroke(canvas, withAlpha(lineColor(line.leg, dark), 105), weight)
                paint.pathEffect = null
            }
        }
        if (route.isEmpty()) return
        for (line in route) {
            val active = road?.takeIf { it.leg === line.leg && !it.leg.straightLine }
            line.leg.accessStart?.let { drawGuideLine(canvas, view, it, line.leg.path.first()) }
            line.leg.accessEnd?.let { drawGuideLine(canvas, view, line.leg.path.last(), it) }
            if (!gpu) {
                if (!line.trace(path, view)) continue
                val dashed = line.leg.mode == Mode.WALK && active == null
                val weight = if (dashed) 4f else 5.5f
                stroke(canvas, withAlpha(halo, 232), weight + 3.5f)
                if (dashed) paint.pathEffect = dash
                stroke(canvas, lineColor(line.leg, dark), weight)
                paint.pathEffect = null
            }
            for (span in line.leg.traffic) {
                if (line.trace(path, view, span.end, span.start)) stroke(canvas, span.flow.color, 5.5f)
            }
            if (active != null && (!gpu || line.leg.traffic.isNotEmpty())) drawProgress(canvas, view, active, line)
            val next = active?.state?.nextPoint
            if (next != null && active.state.projected != null) {
                dot(canvas, view.x(next), view.y(next), 9f, halo)
                dot(canvas, view.x(next), view.y(next), 7f, lineColor(active.leg, dark))
                dot(canvas, view.x(next), view.y(next), 3f, halo)
            }
        }
        for (line in route) {
            val leg = line.leg
            if (!leg.mode.transit) continue
            for (point in listOf(leg.path.first(), leg.path.last())) {
                val x = view.x(point)
                val y = view.y(point)
                dot(canvas, x, y, 7f, halo)
                dot(canvas, x, y, 5.4f, ink)
                dot(canvas, x, y, 3.4f, halo)
            }
        }
        stationStep?.let { step ->
            path.rewind()
            for ((i, p) in step.path.withIndex()) {
                if (i == 0) path.moveTo(view.x(p), view.y(p)) else path.lineTo(view.x(p), view.y(p))
            }
            stroke(canvas, halo, 9f)
            stroke(canvas, 0xff00866b.toInt(), 6f)
        }
        val first = route.first().leg
        endpoint(canvas, view, first.accessStart ?: first.path.first(), "起", 0xff10856e.toInt())
        val last = route.last().leg
        val goal = road?.takeIf { it.leg === last }?.goal ?: last.accessEnd ?: last.path.last()
        endpoint(canvas, view, goal, "终", 0xffd44a46.toInt())
        if (view.zoom >= 14.0) {
            for (leg in journey?.legs.orEmpty()) {
                leg.exit?.let { drawGate(canvas, view, it) }
                leg.entrance?.let { drawGate(canvas, view, it) }
            }
        }
        if (altPlans.isNotEmpty()) {
            val activePlan = journey
            if (activePlan != null && activePlan.minutes > 0) {
                routeMidpoint(activePlan)?.let { mid ->
                    drawRoutePill(canvas, view.x(mid), view.y(mid), "${activePlan.minutes}分", selected = true,
                        borderColor = 0xff007665.toInt(), routeIndex = -1)
                }
            }
            for ((idx, plan) in altPlans) {
                if (plan.minutes <= 0) continue
                routeMidpoint(plan)?.let { mid ->
                    val tone = plan.legs.firstOrNull { it.mode.transit || it.path.isNotEmpty() }?.let { lineColor(it, dark) }
                        ?: 0xff007665.toInt()
                    drawRoutePill(canvas, view.x(mid), view.y(mid), "${plan.minutes}分", selected = false,
                        borderColor = tone, routeIndex = idx)
                }
            }
        }
        val labeled = HashSet<String>()
        for (line in route) {
            val leg = line.leg
            if (!leg.mode.transit) continue
            for ((name, point) in listOf(leg.from to leg.path.first(), leg.to to leg.path.last())) {
                if (name in labeled) continue
                val x = view.x(point)
                val y = view.y(point)
                if (label(canvas, view, Place(name, point), x, y, true, onRoute = true)) labeled.add(name)
            }
        }
        primaryLabels.removeAll { it.place.name in labeled }
        otherLabels.removeAll { it.place.name in labeled }
        busLabels.removeAll { it.place.name in labeled }
    }

    private fun routeMidpoint(plan: Journey): Point? {
        val pts = plan.legs.flatMap { it.path }
        return if (pts.isEmpty()) null else pts[pts.size / 2]
    }

    private fun drawRoutePill(canvas: Canvas, x: Float, y: Float, text: String, selected: Boolean, borderColor: Int, routeIndex: Int) {
        if (!bounds.contains(x, y)) return
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp * 11f
        val halfW = paint.measureText(text) / 2f + 8f * dp
        val halfH = 10.5f * dp
        val offsets = arrayOf(0f to 0f, 0f to -24f * dp, 0f to 24f * dp, 28f * dp to 0f, -28f * dp to 0f)
        val rect = RectF()
        var placed = false
        for ((ox, oy) in offsets) {
            rect.set(x + ox - halfW, y + oy - halfH, x + ox + halfW, y + oy + halfH)
            if (!bounds.contains(rect)) continue
            if (occupied.none { RectF.intersects(rect, it) }) {
                placed = true
                break
            }
        }
        if (!placed) rect.set(x - halfW, y - halfH, x + halfW, y + halfH)
        if (!bounds.contains(rect)) return
        paint.style = Paint.Style.FILL
        paint.color = if (selected) 0xff007665.toInt() else halo
        canvas.drawRoundRect(rect, halfH, halfH, paint)
        if (!selected) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.4f * dp
            paint.color = borderColor
            canvas.drawRoundRect(rect, halfH, halfH, paint)
            paint.style = Paint.Style.FILL
        }
        paint.color = if (selected) Color.WHITE else ink
        val baseline = rect.centerY() - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
        occupied.add(RectF(rect))
        if (routeIndex >= 0) {
            routePillHits.add(RectF(rect.left - 6 * dp, rect.top - 6 * dp, rect.right + 6 * dp, rect.bottom + 6 * dp) to routeIndex)
        }
    }

    private fun drawProgress(canvas: Canvas, view: MapFrame, active: RoadTracker, line: MapLine) {
        val state = active.state
        val match = state.projected ?: return
        val points = active.leg.path
        line.trace(path, view, state.segment)
        val start = points.getOrNull(state.segment) ?: return
        path.moveTo(view.x(start), view.y(start))
        path.lineTo(view.x(match), view.y(match))
        stroke(canvas, 0xff909b9d.toInt(), 5.5f)
    }

    private fun endpoint(canvas: Canvas, view: MapFrame, point: Point, name: String, color: Int) {
        val x = view.x(point)
        val y = view.y(point)
        occupied.add(RectF(x - 13 * dp, y - 13 * dp, x + 13 * dp, y + 13 * dp))
        dot(canvas, x, y, 13f, halo)
        dot(canvas, x, y, 11.5f, color)
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp * 12
        canvas.drawText(name, x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }

    private fun drawAccuracy(canvas: Canvas, view: MapFrame, point: Point, x: Float, y: Float) {
        val meters = accuracy ?: return
        val metersPerPixel = 40_075_016.686 * cos(Math.toRadians(point.lat)) / view.size
        val radius = (meters / metersPerPixel).toFloat()
        if (radius < 9f * dp || x + radius < 0 || y + radius < 0 || x - radius > width || y - radius > height) return
        paint.color = if (dark) 0x325AABFF else 0x242878FA
        canvas.drawCircle(x, y, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp
        paint.color = if (dark) 0x8876BCFF.toInt() else 0x6E2878FA
        canvas.drawCircle(x, y, radius, paint)
        paint.style = Paint.Style.FILL
    }

    private fun locationDot(canvas: Canvas, x: Float, y: Float, mapBearing: Float) {
        val blue = when {
            stalePosition -> 0xff788589.toInt()
            dark -> 0xFF469DFF.toInt()
            else -> 0xFF166CFA.toInt()
        }
        heading?.takeUnless { stalePosition }?.let { angle ->
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(angle - mapBearing)
            canvas.scale(dp, dp)
            paint.color = withAlpha(blue, 50)
            canvas.drawArc(-36f, -36f, 36f, 36f, -120f, 60f, true, paint)
            path.rewind()
            path.moveTo(0f, -23f)
            path.lineTo(8f, -9f)
            path.lineTo(0f, -12f)
            path.lineTo(-8f, -9f)
            path.close()
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = blue
            canvas.drawPath(path, paint)
            canvas.restore()
        }
        dot(canvas, x, y, 10.5f, 0x230C366B)
        dot(canvas, x, y, 9f, Color.WHITE)
        dot(canvas, x, y, 6.6f, blue)
    }

    private fun drawMarkers(canvas: Canvas, view: MapFrame) {
        store.parked?.takeIf { showParked && route.isEmpty() && it.point != selected?.point }?.let { car ->
            val x = view.x(car.point)
            val y = view.y(car.point)
            if (bounds.contains(x, y)) {
                endpoint(canvas, view, car.point, "P", 0xff2063b7.toInt())
                target(car, x, y)
            }
        }
        for (place in favorites) {
            val x = view.x(place.point)
            val y = view.y(place.point)
            if (x !in 0f..width.toFloat() || y !in 0f..height.toFloat()) continue
            if (place.point == selected?.point || route.isNotEmpty()) continue
            target(place, x, y)
            dot(canvas, x, y, 12f, Color.WHITE)
            dot(canvas, x, y, 10.5f, place.marker.color)
            canvas.save()
            canvas.translate(x - 7.5f * dp, y - 7.5f * dp)
            canvas.scale(dp * 15 / 24, dp * 15 / 24)
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            canvas.drawPath(markerPaths.getValue(place.marker.icon), paint)
            paint.style = Paint.Style.FILL
            canvas.restore()
            if (showFavoriteNames && view.zoom >= 11.5) label(canvas, view, place, x, y, true, onRoute = true)
        }
        selected?.takeIf { route.isEmpty() }?.let {
            val x = view.x(it.point)
            val y = view.y(it.point)
            hitTargets.add(RectF(x - 15 * dp, y - 36 * dp, x + 15 * dp, y + 3 * dp) to it)
            drawPin(canvas, x, y, 0f)
        }
        if (picking && !bounds.isEmpty) drawCrosshairPin(canvas, bounds.centerX(), bounds.centerY())
        if (measure.isEmpty()) return
        path.rewind()
        for ((i, point) in measure.withIndex()) {
            val x = view.x(point)
            val y = view.y(point)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        stroke(canvas, halo, 6f)
        stroke(canvas, 0xff157e70.toInt(), 3f)
        var totalMeters = 0L
        for (i in 0 until measure.lastIndex) {
            val a = measure[i]
            val b = measure[i + 1]
            val segMeters = a.distanceTo(b)
            totalMeters += segMeters
            val ax = view.x(a)
            val ay = view.y(a)
            val bx = view.x(b)
            val by = view.y(b)
            if (hypot((bx - ax).toDouble(), (by - ay).toDouble()) >= 44 * dp) {
                drawTag(canvas, (ax + bx) / 2f, (ay + by) / 2f - 12 * dp, distance(segMeters), highlight = false)
            }
        }
        for ((i, point) in measure.withIndex()) {
            val x = view.x(point)
            val y = view.y(point)
            dot(canvas, x, y, 6.5f, halo)
            dot(canvas, x, y, 4.5f, 0xff157e70.toInt())
            if (i == 0 && measure.size > 1) dot(canvas, x, y, 2.2f, halo)
        }
        if (measure.size >= 2) {
            val last = measure.last()
            drawTag(canvas, view.x(last), view.y(last) + 18 * dp,
                "总 " + distance(totalMeters.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), highlight = true)
        }
    }

    private fun drawPin(canvas: Canvas, x: Float, y: Float, lift: Float) {
        dot(canvas, x, y, 5.5f, 0x28062522)
        canvas.save()
        canvas.translate(x, y - lift)
        canvas.scale(dp, dp)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        paint.color = Color.WHITE
        canvas.drawPath(pin, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xff057764.toInt()
        canvas.drawPath(pin, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(0f, -20f, 5f, paint)
        canvas.restore()
    }

    private fun drawCrosshairPin(canvas: Canvas, cx: Float, cy: Float) {
        val accentTone = if (dark) 0xff71e6c8.toInt() else 0xff006f5f.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f * dp
        paint.color = withAlpha(accentTone, 175)
        val inner = 6f * dp
        val outer = 18f * dp
        canvas.drawLine(cx - outer, cy, cx - inner, cy, paint)
        canvas.drawLine(cx + inner, cy, cx + outer, cy, paint)
        canvas.drawLine(cx, cy - outer, cx, cy - inner, paint)
        canvas.drawLine(cx, cy + inner, cx, cy + outer, paint)
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(accentTone, 32)
        canvas.drawCircle(cx, cy, 10f * dp, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f * dp
        paint.color = withAlpha(accentTone, 170)
        canvas.drawCircle(cx, cy, 10f * dp, paint)
        paint.style = Paint.Style.FILL
        drawPin(canvas, cx, cy, if (moving) 6f * dp else 2f * dp)
    }

    private fun drawTag(canvas: Canvas, x: Float, y: Float, text: String, highlight: Boolean) {
        if (!bounds.contains(x, y)) return
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp * 10.5f
        val halfW = paint.measureText(text) / 2f + 7f * dp
        val halfH = 9.5f * dp
        val rect = RectF(x - halfW, y - halfH, x + halfW, y + halfH)
        paint.style = Paint.Style.FILL
        paint.color = if (highlight) 0xff007665.toInt() else withAlpha(halo, 235)
        canvas.drawRoundRect(rect, halfH, halfH, paint)
        if (!highlight) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.1f * dp
            paint.color = if (dark) 0x5571e6c8 else 0x50157e70
            canvas.drawRoundRect(rect, halfH, halfH, paint)
            paint.style = Paint.Style.FILL
        }
        paint.color = if (highlight) Color.WHITE else if (dark) 0xff71e6c8.toInt() else 0xff0e6c5e.toInt()
        val baseline = rect.centerY() - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
    }

    private companion object {
        // The street-only map uses unmodified colors. For transit, blend the basemap
        // with a pale mint (or dark teal) so stop labels take visual precedence.
        private val nightMatrix = ColorMatrix(floatArrayOf(
            0.24f, -0.45f, -0.28f, 0f, 149f,
            -0.24f, 0.01f, -0.28f, 0f, 167f,
            -0.24f, -0.45f, 0.16f, 0f, 173f,
            0f, 0f, 0f, 1f, 0f
        ))
        val NIGHT = ColorMatrixColorFilter(nightMatrix)
        val DAY_TRANSIT = ColorMatrixColorFilter(floatArrayOf(
            0.74f, 0f, 0f, 0f, 64f,
            0f, 0.74f, 0f, 0f, 66f,
            0f, 0f, 0.74f, 0f, 64f,
            0f, 0f, 0f, 1f, 0f
        ))
        val NIGHT_TRANSIT = ColorMatrixColorFilter(ColorMatrix(nightMatrix).apply {
            postConcat(ColorMatrix(floatArrayOf(
                0.80f, 0f, 0f, 0f, 4f,
                0f, 0.80f, 0f, 0f, 7f,
                0f, 0f, 0.80f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f
            )))
        })
    }
}
