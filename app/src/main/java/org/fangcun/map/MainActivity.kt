package org.fangcun.map

import android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs

enum class Page { HOME, CITY, SEARCH, PICK, PLACE, STATION, STARS, TOOLS, SATELLITES, STYLE, MEASURE, SETTINGS, ABOUT, PLAN, DETAILS, RIDE }
enum class Field { PLACE, START, END }

class MainActivity : Ui() {
    internal val pickCityFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) app.cityMaps.importFile(uri)
    }
    lateinit var store: Storage
    val prefs get() = store.prefs
    lateinit var map: MapCanvas
    lateinit var stage: FrameLayout
    val app get() = application as Fangcun
    lateinit var position: MapPosition
    lateinit var rides: RideControls
    private var rendered = Page.HOME
    private lateinit var panel: View
    private var scroller: ScrollView? = null
    val worker = Executors.newFixedThreadPool(2)
    var network: Transit? = null
    val stack = mutableListOf(Page.HOME)
    val page get() = stack.last()
    var field = Field.PLACE
    var query = ""
    var selected: Place? = null
    internal val stationGuide by lazy { StationGuide(this) }
    internal val driveLanes by lazy { DriveLanes(this) }
    var favoriteGroup: String? = null
    val searchOrigin: Point? get() = position.current
    var refreshSearch: (() -> Unit)? = null
    var origin: Place? = null
    var waitingForOrigin = false
    var destination: Place? = null
    var routeMode = RouteMode.TRANSIT
    var walkSource = WalkSource.ONLINE
    var vehicleSource = WalkSource.ONLINE
    val roadSource get() = when (routeMode) {
        RouteMode.WALK -> walkSource
        RouteMode.BIKE, RouteMode.DRIVE -> vehicleSource
        else -> WalkSource.ONLINE
    }
    private val offlineMap get() = when {
        Page.RIDE in stack -> app.ride?.journey?.walkSource == WalkSource.LOCAL
        Page.PLAN in stack -> roadSource == WalkSource.LOCAL
        else -> false
    }
    internal var plannedRoads: OfflineRoads? = null
    var destinationRadius = 0
    var routePreference = RoutePreference.DEFAULT
    var plans = emptyList<Journey>()
    var chosen = 0
    var routing = false
    var routeMessage = ""
    var routeRevision = 0
        private set
    internal var routeRequest: Future<*>? = null
    var resolvingWalk: Leg? = null
    var plannedProvider: Provider? = null
    @Volatile var searchRevision = 0
    var expanded = mutableSetOf<Int>()
    var compact = false
    var editingEndpoints = false
    var points = mutableListOf<Point>()
    private var cityLabel: TextView? = null
    private var mapStatus: String? = null
    private var mapNotice: TextView? = null
    var pickTitleLabel: TextView? = null
    var pickCoordLabel: TextView? = null
    private var locateButton: View? = null
    private var topRideBanner: View? = null
    private var rideRecenterView: View? = null
    var city = "北京"
    private var hudHidden = false
    val wide get() = resources.configuration.screenWidthDp >= 670
    val tiles get() = prefs.getBoolean("tiles", true)
    val lines get() = prefs.getBoolean("lines", true)
    val dense get() = prefs.getBoolean("dense", false)
    val cacheLimit get() = prefs.getInt("cache", 64)
    val themeIndex get() = prefs.getInt("theme", 0)
    val journey get() = when (page) {
        Page.RIDE -> app.ride?.journey
        Page.STATION -> stationGuide.path?.journey
        Page.PLAN, Page.DETAILS -> plans.getOrNull(chosen)
        else -> null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Storage(this)
        position = MapPosition(this)
        rides = RideControls(this)
        map = MapCanvas(this, store, worker)
        map.onMapStatus = {
            mapStatus = it
            updateMapNotice()
        }
        stage = FrameLayout(this)
        val root = FrameLayout(this)
        root.addView(map.vectorHost, MATCH, MATCH)
        root.addView(map, MATCH, MATCH)
        root.addView(stage, MATCH, MATCH)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                or WindowInsetsCompat.Type.ime())
            val lp = stage.layoutParams as FrameLayout.LayoutParams
            if (lp.topMargin != area.top || lp.bottomMargin != area.bottom || lp.leftMargin != area.left || lp.rightMargin != area.right) {
                lp.setMargins(area.left, area.top, area.right, area.bottom)
                stage.layoutParams = lp
            }
            insets
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this) { back() }
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInsets() }
        map.onTap = { p ->
            when (page) {
                Page.MEASURE -> addMeasure(p)
                Page.PICK -> choose(Place("地图选点", p, city))
                Page.HOME -> { hudHidden = !hudHidden; render() }
                Page.PLACE -> back()
                Page.PLAN, Page.DETAILS -> if (!wide && plans.isNotEmpty()) toggleCompact()
                else -> Unit
            }
        }
        map.onPick = { place ->
            when (page) {
                Page.PICK -> choose(place)
                Page.MEASURE -> addMeasure(place.point)
                Page.HOME, Page.PLACE -> select(place)
                Page.SEARCH -> choose(place)
                Page.PLAN -> if (origin == null || destination == null) {
                    field = if (origin == null) Field.START else Field.END
                    choose(place)
                }
                else -> Unit
            }
        }
        map.onMove = {
            updateCity()
            if (page == Page.PICK) updatePickInfo()
        }
        map.onPickRoute = { idx ->
            if (page == Page.PLAN && idx in plans.indices && idx != chosen) {
                chosen = idx
                expanded.clear()
                render()
                fitRoute()
            }
        }
        map.onBearingChanged = { position.updateCompass(it) }
        map.onPan = position::pan
        map.following = { position.centered }
        position.onCenteredChanged = {
            updateLocateState()
            updateRideRecenter()
        }
        if (prefs.contains("lat")) {
            map.move(Point(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lon", 0f).toDouble()),
                prefs.getFloat("zoom", 12.5f).toDouble())
        }
        styleMap()
        if (app.ride != null) stack.add(Page.RIDE)
        render()
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            receiveLocation(intent)
        }
        worker.execute {
            val result = runCatching { Transit(applicationContext) }.getOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (result == null) {
                    toast("无法加载离线站点数据")
                    return@runOnUiThread
                }
                network = result
                map.setNetwork(result.lines, result.stations, result.cities)
                updateCity()
                when (page) {
                    Page.SEARCH, Page.CITY -> refreshSearch?.invoke()
                    Page.ABOUT, Page.PLACE -> render()
                    Page.PLAN -> if (routeMode == RouteMode.TRANSIT && store.queryProvider == null) calculate()
                    else -> Unit
                }
            }
        }
    }

    fun styleMap() {
        dark = when (themeIndex) {
            0 -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            else -> themeIndex == 2
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        map.terrain = tiles && prefs.getBoolean("terrain", false)
        map.satellite = prefs.getBoolean("satellite", false)
        map.showParked = prefs.getBoolean("showParked", true)
        map.showFavoriteNames = prefs.getInt("markers", 2) == 2
        map.showTraffic = prefs.getBoolean("traffic", false)
        map.style(tiles, lines, dense, dark, cacheLimit)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val scrollY = scroller?.scrollY ?: 0
        if (wide) compact = false
        styleMap()
        render()
        scroller?.let { scroll -> scroll.post { scroll.scrollTo(0, scrollY) } }
        if (journey != null && page != Page.RIDE) fitRoute()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == RideNotification.OPEN && app.ride != null) show(Page.RIDE)
        else receiveLocation(intent)
    }
    override fun onStart() {
        super.onStart()
        position.start()
        rides.attach()
        app.walkingMaps.changed = ::refreshOfflineMaps
        app.cityMaps.changed = ::refreshOfflineMaps
        refreshOfflineMaps()
    }
    private fun refreshOfflineMaps() {
        val maps = app.walkingMaps
        val cities = app.cityMaps
        val changed = map.walkArea !== maps.area || map.cityGraph !== cities.graph
        map.walkArea = maps.area
        map.cityGraph = cities.graph
        map.invalidate()
        when (page) {
            Page.STYLE -> render()
            Page.PLACE, Page.DETAILS -> if (changed) render()
            Page.PLAN -> if (roadSource == WalkSource.LOCAL) {
                val roads = app.offlineRoads(routeMode)
                if (roads != plannedRoads || !roads.available) calculate() else render()
            }
            else -> Unit
        }
    }
    override fun onResume() {
        super.onResume()
        map.resume()
    }
    override fun onPause() {
        map.pause()
        super.onPause()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) map.lowMemory()
    }
    override fun onStop() {
        app.walkingMaps.changed = null
        app.cityMaps.changed = null
        app.changed = null
        position.stop()
        prefs.edit().putFloat("lat", map.center.lat.toFloat()).putFloat("lon", map.center.lon.toFloat())
            .putFloat("zoom", map.zoom.toFloat()).apply()
        super.onStop()
    }
    override fun onDestroy() {
        worker.shutdownNow()
        map.close()
        super.onDestroy()
    }

    private fun updateCity() {
        val center = map.center
        val region = network?.regions?.at(center)?.city.orEmpty().removeSuffix("市")
        val nearest = network?.cities?.minByOrNull { it.point.distanceTo(center) } ?: return
        city = region.ifBlank { if (center.distanceTo(nearest.point) < 100000) nearest.name else "" }
        cityLabel?.text = city.ifBlank { "城市" }
    }
    fun updatePickInfo() {
        val center = map.center
        pickCoordLabel?.text = center.coords()
        val stations = network?.stations
        var nearest: Place? = null
        var bestDist = 501
        if (stations != null) {
            for (stop in stations) {
                if (abs(stop.point.lat - center.lat) > 0.006 || abs(stop.point.lon - center.lon) > 0.007) continue
                val d = stop.point.distanceTo(center)
                if (d < bestDist) {
                    bestDist = d
                    nearest = stop
                }
            }
        }
        pickTitleLabel?.text = when {
            nearest != null -> "近 ${nearest.name} · ${distance(bestDist)}"
            city.isNotBlank() -> "$city · 地图选点"
            else -> "地图选点"
        }
    }
    private fun updateLocateState() {
        val btn = locateButton ?: return
        val active = position.centered && position.current != null
        if (active) {
            btn.background = shape(mint, 15, color(0x52006F5F, 0x5571E6C8), 1.5f)
            btn.elevation = dp(5).toFloat()
        } else {
            btn.card(15)
        }
    }
    private fun updateRideRecenter() {
        val pill = rideRecenterView ?: return
        val show = page == Page.RIDE && app.ride?.road != null && !position.centered && app.ride?.finished != true
        pill.visibility = if (show) View.VISIBLE else View.GONE
    }
    fun locate(asField: Boolean = false) = position.locate(asField)
    fun open(uri: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        catch (_: android.content.ActivityNotFoundException) { toast("找不到可打开链接的浏览器") }
    }
    fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(stage.windowToken, 0)
    }
    internal fun invalidateRoute() {
        routeRevision++
        routeRequest?.cancel(true)
        routeRequest = null
        plannedRoads = null
    }
    fun show(next: Page) {
        if (next == Page.HOME) {
            stack.clear()
            invalidateRoute()
        }
        if (stack.lastOrNull() != next) stack.add(next)
        compact = false
        hudHidden = false
        render()
    }
    fun back() {
        val previous = page
        if (compact || hudHidden) {
            compact = false
            hudHidden = false
        } else if (stack.size > 1) {
            if (page == Page.PLAN) invalidateRoute()
            if (page == Page.MEASURE) points.clear()
            stack.removeAt(stack.lastIndex)
            if (page == Page.RIDE && app.ride == null) stack.removeAt(stack.lastIndex)
        } else {
            // Match Android's launcher Back behaviour so a quick return reuses the live map.
            if (!moveTaskToBack(false)) finish()
            return
        }
        if (page == Page.PLAN && (previous == Page.SETTINGS ||
                roadSource == WalkSource.ONLINE && plannedProvider != store.queryProvider ||
                roadSource == WalkSource.LOCAL && plannedRoads != app.offlineRoads(routeMode))) {
            calculate()
            return
        }
        render()
        if (previous == Page.STATION && page == Page.DETAILS) fitRoute()
        if (page == Page.PLAN) {
            if (waitingForOrigin) useLocatedOrigin()
            fitRoute()
        }
    }
    fun toggleCompact() {
        compact = !compact
        render()
        fitRoute()
    }
    fun overlays() {
        map.destinationRadius = when (page) {
            Page.RIDE -> app.ride?.destinationRadius ?: 0
            Page.PLAN, Page.DETAILS -> destinationRadius
            else -> 0
        }
        map.radiusCenter = if (page == Page.RIDE) app.ride?.destination?.point else destination?.point
        map.measuring = page == Page.MEASURE
        map.picking = page == Page.PICK
        map.stalePosition = position.current == null
        map.road = if (page == Page.RIDE) app.ride?.road else null
        map.stationStep = if (page == Page.STATION) stationGuide.step else null
        map.stationGates = if (page == Page.PLACE) selected?.let { network?.gatesAt(it.point) }.orEmpty() else emptyList()
        val alts = if (page == Page.PLAN && plans.size > 1) {
            plans.mapIndexedNotNull { idx, plan -> if (idx != chosen) idx to plan else null }
        } else emptyList()
        map.overlays(position.marker, if (page == Page.PLACE) selected else null, if (prefs.getInt("markers", 2) == 0) emptyList() else store.favorites,
            journey, points, alts)
    }
    private fun addMeasure(p: Point) {
        points.add(p)
        render()
    }

    private fun float(view: View, gravity: Int, w: Int, h: Int, side: Int, vertical: Int) {
        stage.addView(view, FrameLayout.LayoutParams(w, h, gravity).apply {
            setMargins(dp(side), dp(vertical), dp(side), dp(vertical))
        })
    }
    private fun updateInsets() {
        if (!::panel.isInitialized || stage.height <= 0) return
        val side = if (wide && page != Page.HOME) panel.width + dp(24) else 0
        val top = when {
            page == Page.HOME && !hudHidden -> dp(76)
            topRideBanner != null -> topRideBanner!!.height + dp(8)
            page == Page.RIDE && !wide -> dp(64)
            else -> 0
        }
        val bottom = if (hudHidden || side != 0) 0 else (panel.height + dp(12)).coerceAtMost(stage.height * 4 / 5)
        map.setInsets(stage.left + side, stage.top + top, map.width - stage.right, map.height - stage.bottom + bottom)
    }
    private fun updateMapNotice() {
        val label = mapNotice ?: return
        val error = mapStatus
        label.visibility = if (error == null) View.GONE else View.VISIBLE
        if (error != null) {
            label.text = if (page == Page.RIDE) "底图加载失败 · 重试" else "${store.provider?.label}底图 · $error  ·  点按重试"
        }
    }

    fun render() {
        val samePage = page == rendered
        val savedScrollY = if (samePage) scroller?.scrollY ?: 0 else 0
        mapNotice = null
        locateButton = null
        topRideBanner = null
        rideRecenterView = null
        pickTitleLabel = null
        pickCoordLabel = null
        val fill = page == Page.SEARCH || page == Page.CITY || page == Page.SATELLITES
        map.syncProvider(coveredByPanel = fill && !wide, offline = offlineMap)
        map.keepScreenOn = page == Page.RIDE
        if (page != rendered) {
            when (page) {
                Page.RIDE -> {
                    position.enterRide()
                    if (rendered != Page.SATELLITES) position.recenter()
                }
                Page.PICK, Page.PLACE, Page.STATION, Page.PLAN, Page.DETAILS, Page.MEASURE -> position.pan()
                else -> Unit
            }
            if (rendered == Page.RIDE && page != Page.SATELLITES) position.exitRide()
            rendered = page
        }
        refreshSearch = null
        position.sync()
        searchRevision++
        if (page != Page.SEARCH && page != Page.CITY) hideKeyboard()
        stage.removeAllViews()
        scroller = null
        cityLabel = null
        overlays()
        if (hudHidden) {
            val restore = label("点按恢复界面", 13, Color.WHITE, true).apply {
                background = shape(0xBA142C29.toInt(), 99)
                pad(16, 9)
                elevation = dp(4).toFloat()
                hit(99) { hudHidden = false; render() }
            }
            panel = restore
            float(restore, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, WRAP, WRAP, 14, 24)
            updateInsets()
            return
        }
        val home = page == Page.HOME
        val side = wide && !home
        val rideTopMode = page == Page.RIDE && app.ride?.road != null && !wide
        val width = if (wide) dp(356) else MATCH
        val controls = if (rideTopMode) null else position.controls()
        var homeTopStack: View? = null
        if (home) {
            val topStack = col().apply {
                clipChildren = false
                clipToPadding = false
                add(searchBar(), MATCH, WRAP)
                gap(8)
                add(row().apply {
                    clipChildren = false
                    if (controls != null) add(controls, WRAP)
                    add(Space(context), 0, 1, 1f)
                    add(row().apply {
                        card(14)
                        pad(10, 8)
                        minimumHeight = dp(40)
                        add(label(store.provider?.label ?: "内置", 13, accent, true).oneLine(), WRAP)
                        add(glyph(Icon.Down, accent, 14), dp(18), dp(18))
                        contentDescription = "切换 SDK"
                        hit(14) { switchProvider() }
                    }, WRAP)
                }, MATCH, WRAP)
            }
            homeTopStack = topStack
            float(topStack, Gravity.TOP or Gravity.START, width, WRAP, 14, 12)
        } else if (controls != null) {
            float(controls, Gravity.TOP or if (side) Gravity.END else Gravity.START, WRAP, WRAP, 14, 14)
        }
        val content = col()
        val body = if (home) row() else col()
        var roadOverlay: RoadOverlay? = null
        when (page) {
            Page.HOME -> body.homeBar()
            Page.SEARCH, Page.CITY -> searchContent(content, body)
            Page.SATELLITES -> {
                header(content, "卫星检测", position.stopButton())
                body.add(SatellitePanel(this))
            }
            Page.PLACE -> placeContent(body)
            Page.STATION -> stationGuide.content(body)
            Page.PLAN -> planContent(body)
            Page.DETAILS -> detailsContent(body)
            Page.RIDE -> roadOverlay = rides.content(body, topMode = rideTopMode)
            else -> toolsContent(body)
        }
        roadOverlay?.topBanner?.let { banner ->
            topRideBanner = banner
            float(banner, Gravity.TOP or Gravity.START, MATCH, WRAP, 10, 6)
            banner.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInsets() }
            position.compactSatellitePill()?.let { sat ->
                stage.addView(sat, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(12), dp(14), dp(12), dp(8))
                })
                banner.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    val lp = sat.layoutParams as FrameLayout.LayoutParams
                    val targetTop = banner.height + dp(14)
                    if (lp.topMargin != targetTop) {
                        lp.topMargin = targetTop
                        sat.layoutParams = lp
                    }
                }
                position.compactDirectionPill()?.let { direction ->
                    stage.addView(direction, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
                        setMargins(dp(12), dp(14), dp(12), dp(8))
                    })
                    banner.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        val lp = direction.layoutParams as FrameLayout.LayoutParams
                        val targetTop = banner.height + dp(14)
                        if (lp.topMargin != targetTop) {
                            lp.topMargin = targetTop
                            direction.layoutParams = lp
                        }
                    }
                }
            }
        }
        if (store.provider != null && (!fill || side)) {
            val notice = label("", 13, coral, true).apply {
                card(14)
                pad(12, 10)
                maxWidth = dp(300)
                hit(14) { map.retryMap() }
            }
            mapNotice = notice
            updateMapNotice()
            val top = when { home -> 124; controls != null -> 66; else -> 14 }
            float(notice, Gravity.TOP or if (side) Gravity.END else Gravity.CENTER_HORIZONTAL, WRAP, WRAP, 14, top)
            homeTopStack?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = notice.layoutParams as FrameLayout.LayoutParams
                val targetTop = (homeTopStack?.height ?: 0) + dp(20)
                if (lp.topMargin != targetTop) {
                    lp.topMargin = targetTop
                    notice.layoutParams = lp
                }
            }
            topRideBanner?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = notice.layoutParams as FrameLayout.LayoutParams
                val targetTop = (topRideBanner?.height ?: 0) + dp(52)
                if (lp.topMargin != targetTop) {
                    lp.topMargin = targetTop
                    notice.layoutParams = lp
                }
            }
        }
        panel = if (home) body.apply { pad(8); card(21) } else {
            val fraction = when (page) {
                Page.DETAILS -> 0.66f
                Page.PLAN -> 0.62f
                Page.STATION -> 0.56f
                Page.RIDE -> if (rideTopMode) 0.42f else 0.52f
                Page.MEASURE, Page.PICK -> 0.45f
                else -> 0.78f
            }
            content.apply {
                pad(14, 9)
                card(22)
                if (!fill && !side) {
                    val handle = row().apply {
                        gravity = Gravity.CENTER
                        pad(0, 3)
                        add(View(context).apply { background = shape(if (dark) 0x4DAAC2BE else 0x45526B68, 2) }, dp(36), dp(4))
                    }
                    if ((page == Page.PLAN || page == Page.DETAILS) && plans.isNotEmpty()) {
                        var startY = 0f
                        handle.setOnTouchListener { _, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> { startY = event.rawY; true }
                                MotionEvent.ACTION_UP -> {
                                    val dy = event.rawY - startY
                                    if (dy > dp(28) && !compact) toggleCompact()
                                    else if (dy < -dp(28) && compact) toggleCompact()
                                    else if (abs(dy) < dp(10)) toggleCompact()
                                    true
                                }
                                else -> true
                            }
                        }
                    }
                    addView(handle, 0, LinearLayout.LayoutParams(MATCH, WRAP))
                }
                val scroll = object : ScrollView(this@MainActivity) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                        val max = (stage.height * fraction).toInt()
                        val spec = if (fill || side || max == 0) heightMeasureSpec else
                            MeasureSpec.makeMeasureSpec(minOf(max, MeasureSpec.getSize(heightMeasureSpec)), MeasureSpec.AT_MOST)
                        super.onMeasure(widthMeasureSpec, spec)
                    }
                }
                scroller = scroll
                scroll.isVerticalScrollBarEnabled = false
                scroll.addView(body, MATCH, WRAP)
                add(scroll)
                if (page == Page.PLAN && !compact) planFooter(this)
            }
        }
        float(panel, (if (side || fill) Gravity.TOP else Gravity.BOTTOM) or Gravity.START, width,
            if (fill) MATCH else WRAP, if (home) 14 else 10, 10)
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInsets() }
        if (samePage && savedScrollY > 0) {
            scroller?.let { scroll -> scroll.post { scroll.scrollTo(0, savedScrollY) } }
        }
        roadOverlay?.speedBadge?.let { badge ->
            float(badge, Gravity.START or Gravity.BOTTOM, dp(58), dp(58), 14, 180)
            panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = badge.layoutParams as FrameLayout.LayoutParams
                val targetBottom = panel.height + dp(20)
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    badge.layoutParams = lp
                }
            }
        }
        roadOverlay?.recenterPill?.let { pill ->
            rideRecenterView = pill
            updateRideRecenter()
            float(pill, Gravity.END or Gravity.BOTTOM, WRAP, WRAP, 14, 186)
            panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = pill.layoutParams as FrameLayout.LayoutParams
                val targetBottom = panel.height + dp(24)
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    pill.layoutParams = lp
                }
            }
        }
        val showLocate = !rideTopMode && (page == Page.RIDE && (app.ride?.road == null || app.ride?.nextLine != null ||
            app.ride?.road?.state?.phase == RoadPhase.OFF_ROUTE))
        if (home || showLocate || page == Page.MEASURE || page == Page.PICK || page == Page.PLACE || (side && page != Page.RIDE) || compact) {
            val buttons = col().apply {
                if (home) {
                    add(iconButton(Icon.Layers, "地图显示") { show(Page.STYLE) }.apply { card(15) }, dp(46), dp(46))
                    gap(9)
                }
                if (page != Page.RIDE && (resources.configuration.screenHeightDp > 480 || wide)) {
                    add(col().apply {
                        card(15)
                        add(iconButton(Icon.Plus, "放大") { map.zoomBy(1.0) }, dp(46), dp(46))
                        add(View(context).apply { setBackgroundColor(border) }, dp(26), dp(1)).also {
                            (getChildAt(childCount - 1).layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
                        }
                        add(iconButton(Icon.Minus, "缩小") { map.zoomBy(-1.0) }, dp(46), dp(46))
                    })
                    gap(9)
                }
                val loc = iconButton(Icon.Locate, "定位", accent) {
                    if (page == Page.RIDE) position.recenter() else locate()
                }.apply { card(15) }
                locateButton = loc
                updateLocateState()
                add(loc, dp(46), dp(46))
            }
            float(buttons, Gravity.END or Gravity.BOTTOM, dp(46), WRAP, 14, 42)
            if (!side) panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = buttons.layoutParams as FrameLayout.LayoutParams
                val targetBottom = panel.height + dp(46)
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    buttons.layoutParams = lp
                }
            }
        }
    }

    private fun searchBar() = row().apply {
        card(18)
        pad(11, 9)
        minimumHeight = dp(52)
        add(ImageView(context).apply {
            background = shape(jade, 10)
            setImageResource(R.drawable.mark)
            contentDescription = "方寸"
        }, dp(32), dp(32))
        gap(10)
        add(glyph(Icon.Search, secondary, 18), dp(18), dp(22))
        gap(7)
        add(label("搜索地点、地铁站", 15, secondary).oneLine(), 0, WRAP, 1f)
        gap(6)
        add(View(context).apply { setBackgroundColor(0x306A8980) }, dp(1), dp(18))
        gap(6)
        add(row().apply {
            pad(4, 2)
            cityLabel = label(city.ifBlank { "城市" }, 14, accent, true).oneLine().apply { maxWidth = dp(76) }
            add(cityLabel!!, WRAP)
            add(glyph(Icon.Down, accent, 14), dp(16), dp(18))
            contentDescription = "切换城市"
            hit(12) { query = ""; show(Page.CITY) }
        }, WRAP)
        hit(18) { search(Field.PLACE) }
    }
    private fun LinearLayout.homeBar() {
        add(button("收藏", Icon.Star, plain = true) { show(Page.STARS) }, 0, dp(48), 1f)
        add(button("工具", Icon.Tools, plain = true) { show(Page.TOOLS) }, 0, dp(48), 1f)
        add(button(if (app.ride != null) "导航中" else "路线", Icon.Route, primary = true) {
            if (app.ride != null) show(Page.RIDE) else startPlanning(null, null)
        }, 0, dp(48), 1.35f)
    }
    fun header(body: LinearLayout, title: String, extra: View? = null) {
        body.add(row().apply {
            add(label(title, 21, ink, true).oneLine(), 0, WRAP, 1f)
            if (extra != null) add(extra, WRAP, dp(46))
            add(iconButton(if (stack.size > 2) Icon.Back else Icon.Close, "返回") { back() }, dp(42), dp(46))
        })
    }
}
