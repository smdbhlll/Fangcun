package org.fangcun.map

import android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors

enum class Page { HOME, CITY, SEARCH, PICK, PLACE, STARS, TOOLS, SATELLITES, STYLE, MEASURE, SETTINGS, ABOUT, PLAN, DETAILS, RIDE }
enum class Field { PLACE, START, END }

class MainActivity : Ui() {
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
    val searchOrigin: Point? get() = position.current
    var refreshSearch: (() -> Unit)? = null
    var origin: Place? = null
    var waitingForOrigin = false
    var destination: Place? = null
    var routeMode = RouteMode.TRANSIT
    var routePreference = RoutePreference.DEFAULT
    var plans = emptyList<Journey>()
    var chosen = 0
    var routing = false
    var routeMessage = ""
    var routeRevision = 0
    var resolvingWalk: Leg? = null
    var plannedProvider: Provider? = null
    @Volatile var searchRevision = 0
    var expanded = mutableSetOf<Int>()
    var compact = false
    var points = mutableListOf<Point>()
    private var cityLabel: TextView? = null
    private var mapStatus: String? = null
    private var mapNotice: TextView? = null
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
        map.onMove = ::updateCity
        map.onPan = position::pan
        map.following = { position.centered }
        if (prefs.contains("lat")) {
            map.move(Point(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lon", 0f).toDouble()),
                prefs.getFloat("zoom", 12.5f).toDouble())
        }
        styleMap()
        if (app.ride != null) stack.add(Page.RIDE)
        render()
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
                    Page.ABOUT -> render()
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
    }
    override fun onStart() {
        super.onStart()
        position.start()
        rides.attach()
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
    fun locate(asField: Boolean = false) = position.locate(asField)
    fun open(uri: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        catch (_: android.content.ActivityNotFoundException) { toast("找不到可打开链接的浏览器") }
    }
    fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(stage.windowToken, 0)
    }
    fun show(next: Page) {
        if (next == Page.HOME) stack.clear()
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
            if (page == Page.PLAN) routeRevision++
            if (page == Page.MEASURE) points.clear()
            stack.removeAt(stack.lastIndex)
            if (page == Page.RIDE && app.ride == null) stack.removeAt(stack.lastIndex)
        } else {
            // Match Android's launcher Back behaviour so a quick return reuses the live map.
            if (!moveTaskToBack(false)) finish()
            return
        }
        if (page == Page.PLAN && (previous == Page.SETTINGS || plannedProvider != store.queryProvider)) {
            calculate()
            return
        }
        render()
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
        map.measuring = page == Page.MEASURE
        map.stalePosition = position.current == null
        map.road = if (page == Page.RIDE) app.ride?.road else null
        map.stationGates = if (page == Page.PLACE) selected?.let { network?.gatesAt(it.point) }.orEmpty() else emptyList()
        map.overlays(position.marker, if (page == Page.PLACE) selected else null, store.favorites, journey, points)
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
        mapNotice = null
        val fill = page == Page.SEARCH || page == Page.CITY || page == Page.SATELLITES
        map.syncProvider(coveredByPanel = fill && !wide)
        map.keepScreenOn = page == Page.RIDE
        if (page != rendered) {
            when (page) {
                Page.RIDE -> if (rendered != Page.SATELLITES) position.recenter()
                Page.PICK, Page.PLACE, Page.PLAN, Page.DETAILS, Page.MEASURE -> position.pan()
                else -> Unit
            }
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
            updateInsets()
            return
        }
        val home = page == Page.HOME
        val side = wide && !home
        val width = if (wide) dp(356) else MATCH
        if (home) float(searchBar(), Gravity.TOP or Gravity.START, width, dp(56), 14, 14)
        val controls = position.controls()
        if (home) {
            val hud = row().apply {
                if (controls != null) add(controls, WRAP)
                add(Space(context), 0, 1, 1f)
                add(row().apply {
                    card(14)
                    pad(10, 0)
                    add(label(store.provider?.label ?: "内置", 14, accent, true), WRAP)
                    add(glyph(Icon.Down, accent, 15), dp(19), dp(20))
                    contentDescription = "切换 SDK"
                    hit { switchProvider() }
                }, WRAP, dp(44))
            }
            float(hud, Gravity.TOP or Gravity.START, width, WRAP, 14, 80)
        } else if (controls != null) {
            float(controls, Gravity.TOP or if (side) Gravity.END else Gravity.START, WRAP, WRAP, 14, 14)
        }
        if (store.provider != null && (!fill || side)) {
            val notice = label("", 13, coral, true).apply {
                card(14)
                pad(12, 10)
                maxWidth = dp(300)
                hit { map.retryMap() }
            }
            mapNotice = notice
            updateMapNotice()
            val top = when { home -> 134; controls != null -> 68; else -> 14 }
            float(notice, Gravity.TOP or if (side) Gravity.END else Gravity.CENTER_HORIZONTAL, WRAP, WRAP, 14, top)
        }
        val content = col()
        val body = if (home) row() else col()
        when (page) {
            Page.HOME -> body.homeBar()
            Page.SEARCH, Page.CITY -> searchContent(content, body)
            Page.SATELLITES -> {
                header(content, "卫星检测", position.stopButton())
                body.add(SatellitePanel(this))
            }
            Page.PLACE -> placeContent(body)
            Page.PLAN -> planContent(body)
            Page.DETAILS -> detailsContent(body)
            Page.RIDE -> rides.content(body)
            else -> toolsContent(body)
        }
        panel = if (home) body.apply { pad(8); card(21) } else {
            val fraction = when (page) {
                Page.DETAILS -> 0.66f
                Page.PLAN -> 0.59f
                Page.RIDE -> 0.52f
                Page.MEASURE, Page.PICK -> 0.45f
                else -> 0.78f
            }
            content.apply {
                pad(15, 10)
                card(22)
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
            }
        }
        float(panel, (if (side || fill) Gravity.TOP else Gravity.BOTTOM) or Gravity.START, width,
            if (fill) MATCH else WRAP, if (home) 14 else 10, 10)
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInsets() }
        val showLocate = page == Page.RIDE && (app.ride?.road == null || app.ride?.nextLine != null ||
            app.ride?.road?.state?.phase == RoadPhase.OFF_ROUTE)
        if (home || showLocate || page == Page.MEASURE || page == Page.PICK || page == Page.PLACE || (side && page != Page.RIDE) || compact) {
            val buttons = col().apply {
                if (home) {
                    add(iconButton(Icon.Layers, "地图显示") { show(Page.STYLE) }.apply { card(15) }, dp(48), dp(48))
                    gap(10)
                }
                if (page != Page.RIDE && (resources.configuration.screenHeightDp > 480 || wide)) {
                    add(col().apply {
                        card(15)
                        add(iconButton(Icon.Plus, "放大") { map.zoomBy(1.0) }, dp(48), dp(48))
                        add(iconButton(Icon.Minus, "缩小") { map.zoomBy(-1.0) }, dp(48), dp(48))
                    })
                    gap(10)
                }
                add(iconButton(Icon.Locate, "定位", accent) {
                    if (page == Page.RIDE) position.recenter() else locate()
                }.apply { card(15) }, dp(48), dp(48))
            }
            float(buttons, Gravity.END or Gravity.BOTTOM, dp(48), WRAP, 14, 36)
            if (!side) panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val lp = buttons.layoutParams as FrameLayout.LayoutParams
                lp.bottomMargin = panel.height + dp(44)
                buttons.layoutParams = lp
            }
        }
    }

    private fun searchBar() = row().apply {
        card(18)
        pad(12, 0)
        add(ImageView(context).apply {
            background = shape(jade, 10)
            setImageResource(R.drawable.mark)
        }, dp(33), dp(33))
        gap(7)
        add(label("方寸", 18, ink, true), WRAP)
        gap(12)
        add(View(context).apply { setBackgroundColor(0x306A8980) }, dp(1), dp(20))
        gap(10)
        add(glyph(Icon.Search, secondary, 18), dp(18), dp(24))
        gap(6)
        add(label("地点、地铁站", 15, secondary).oneLine(), 0, WRAP, 1f)
        add(row().apply {
            pad(3, 0)
            cityLabel = label(city.ifBlank { "城市" }, 14, accent, true).oneLine().apply { maxWidth = dp(74) }
            add(cityLabel!!, WRAP)
            add(glyph(Icon.Down, accent, 14), dp(16), dp(18))
            hit { query = ""; show(Page.CITY) }
        }, WRAP, MATCH)
        hit { search(Field.PLACE) }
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
