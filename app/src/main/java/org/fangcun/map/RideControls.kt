package org.fangcun.map

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class RoadOverlay(val topBanner: View? = null, val speedBadge: View? = null, val recenterPill: View? = null)

private class TransitTrackView(private val ui: Ui, private val index: Int, private val total: Int) : View(ui) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || total <= 0) return
        val pad = ui.dp(10).toFloat()
        val cy = h / 2f
        val span = (w - pad * 2).coerceAtLeast(1f)
        val fraction = if (index < 0) 0f else (index.toFloat() / total).coerceIn(0f, 1f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = ui.dp(4).toFloat()
        paint.color = ui.color(0xD5E3DF, 0x264440)
        canvas.drawLine(pad, cy, w - pad, cy, paint)
        if (fraction > 0f) {
            paint.color = ui.accent
            canvas.drawLine(pad, cy, pad + span * fraction, cy, paint)
        }
        val dots = minOf(total, 12)
        for (i in 0..dots) {
            val f = i.toFloat() / dots
            val x = pad + span * f
            paint.color = if (f <= fraction) ui.accent else ui.color(0xB8CCC7, 0x3D5B57)
            canvas.drawCircle(x, cy, ui.dp(3).toFloat(), paint)
        }
        val cx = pad + span * fraction
        paint.color = ui.paper
        canvas.drawCircle(cx, cy, ui.dp(7).toFloat(), paint)
        paint.color = ui.jade
        canvas.drawCircle(cx, cy, ui.dp(4.8f.roundToInt()).toFloat(), paint)
    }
}

class RideControls(private val host: MainActivity) {
    private val app get() = host.app
    private var requested: Journey? = null
    private var starting = false
    private var refreshRoad: (() -> Unit)? = null
    private var displayedRoad: RoadTracker? = null
    private var displayedAction = ""
    private var displayedStatus = ""
    private var displayedJunction: Junction? = null
    private var displayedGuide: LaneGuide? = null
    private val notifications = host.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) host.toast("通知已关闭，可在导航页查看进度")
        launch()
    }
    fun attach() {
        app.changed = ::changed
        if (host.page == Page.RIDE || host.page == Page.HOME || host.page == Page.DETAILS || host.page == Page.PLAN) changed()
    }
    private fun changed() {
        with(host) {
            val trip = app.ride
            val road = trip?.road
            if (trip == null && app.pending == null) starting = false
            when {
                trip != null && starting -> {
                    starting = false
                    show(Page.RIDE)
                }
                trip == null && page == Page.RIDE -> {
                    back()
                    if (page == Page.DETAILS) fitRoute()
                }
                page == Page.RIDE -> {
                    if ((displayedRoad == null) != (road == null)) position.recenter()
                    if (road != null && road === displayedRoad && road.state.action == displayedAction &&
                        displayedStatus == trip.replanStatus && displayedJunction == road.state.junction &&
                        displayedGuide == road.state.laneDiagram && refreshRoad != null) {
                        refreshRoad?.invoke()
                        overlays()
                    } else render()
                }
                trip == null && page in listOf(Page.HOME, Page.PLAN, Page.DETAILS) -> render()
            }
        }
    }
    fun begin(plan: Journey) {
        if (app.ride != null) return host.show(Page.RIDE)
        if (starting || requested != null) return
        host.position.access.ensure {
            if (!app.positions.enabled) {
                host.position.access.settings("请开启系统定位后开始导航。", false)
                return@ensure
            }
            if (!host.precise() && plan.legs.none { it.mode.transit }) {
                host.position.access.settings("转向提示需要精确位置，请在权限中开启。", true)
                return@ensure
            }
            requested = plan
            if (Build.VERSION.SDK_INT >= 33 && host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                if (host.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                    AlertDialog.Builder(host.dialogContext()).setMessage("允许通知后，锁屏时也能看到导航进度。")
                        .setOnCancelListener { requested = null }
                        .setPositiveButton("允许通知") { _, _ -> notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                        .setNegativeButton("仅看应用内提示") { _, _ -> launch() }.show().apply { host.run { styleDialog() } }
                } else notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else launch()
        }
    }
    private fun launch() {
        val plan = requested ?: return
        requested = null
        if (!host.locatable() || host.journey !== plan || app.ride != null) return
        val trip = Navigation(plan, host.destination ?: return, host.plannedProvider, host.routePreference,
            host.prefs.getInt("advanceStops", 2), host.prefs.getInt("alertRadius", 0), host.destinationRadius)
        if (trip.road == null && trip.transit == null) {
            host.toast("这条路线缺少道路轨迹，请重新规划")
            return
        }
        trip.offlineRoads = host.plannedRoads
        if (plan.driving) trip.laneAtlas = host.driveLanes.atlasFor(plan)
        app.pending = trip
        starting = true
        try {
            host.startForegroundService(Intent(host, RideService::class.java).setAction(RideService.START))
        } catch (_: RuntimeException) {
            app.pending = null
            starting = false
            host.toast("无法启动导航，请检查定位权限")
        }
    }
    private fun command(action: String) {
        host.startService(Intent(host, RideService::class.java).setAction(action))
    }
    private fun confirmStop() = with(host) {
        if (app.ride?.finished == true) {
            command(RideService.STOP)
            return@with
        }
        AlertDialog.Builder(dialogContext())
            .setTitle("结束导航")
            .setMessage("确定要结束本次导航吗？")
            .setNegativeButton("继续导航", null)
            .setPositiveButton("结束导航") { _, _ -> command(RideService.STOP) }
            .show().styleDialog().apply {
                getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(coral)
            }
    }
    fun content(body: LinearLayout, topMode: Boolean = false): RoadOverlay = with(host) {
        val trip = app.ride ?: return@with RoadOverlay()
        val road = trip.road
        displayedRoad = road
        refreshRoad = null
        if (road != null) {
            return@with roadContent(body, trip, road, topMode)
        }
        val state = trip.transit?.state ?: return@with RoadOverlay()
        val leg = state.line.leg
        val next = state.next
        val end = state.index == state.line.count
        val forward = when {
            trip.hasFollowingWalk -> if (next == null) "步行至终点" else "步行换乘"
            state.finished -> "已到站"
            end -> "确认换乘"
            state.index < 0 -> "我已上车"
            else -> "下一站"
        }
        header(body, leg.title)
        body.add(row().apply {
            background = shape(mint)
            pad(14, 12)
            add(col().apply {
                val labelText = when {
                    state.index < 0 -> "上车站"
                    end && next != null -> "换乘站"
                    end -> "下车站"
                    else -> state.status
                }
                add(label(labelText, 13, secondary))
                gap(4)
                add(label(state.station, 20, ink, true))
            }, 0, WRAP, 1f)
            gap()
            add(label(when {
                end -> "已到站"
                state.index < 0 -> "共 ${state.remaining} 站"
                else -> "还剩 ${state.remaining} 站"
            }, 19, accent, true), WRAP)
        })
        if (state.line.count > 0) {
            body.gap(8)
            body.add(TransitTrackView(host, state.index, state.line.count), MATCH, dp(18))
            body.add(row().apply {
                add(label(leg.from, 11, secondary).oneLine(), 0, WRAP, 1f)
                add(label(leg.to, 11, secondary).oneLine().apply { gravity = Gravity.END }, 0, WRAP, 1f)
            })
        }
        val hint = when {
            trip.hasFollowingWalk -> "请在${leg.to}下车，稍后自动开始步行引导。"
            state.finished -> "请在${leg.to}下车，90 秒后自动结束提醒。"
            end && next != null -> "请换乘 ${next.leg.title}，在${next.leg.from}上车"
            state.index < 0 -> listOf(leg.direction.takeIf { it.isNotBlank() }?.let { "开往 $it" }, "${leg.to}下车").filterNotNull().joinToString(" · ")
            else -> "下一站 ${state.line.name(state.index + 1)}  ·  ${leg.to}下车"
        }
        if (state.reminder.isNotBlank() && !end) body.add(label(state.reminder, 16, accent, true))
        if (state.connection.isNotEmpty() && (end || state.remaining <= 2)) body.note(state.connection)
        if (state.connection.isEmpty() || !end && (state.remaining != 1 || state.reminder.isEmpty())) body.note(hint)
        if (state.index < 0) leg.entrance?.let { body.note("从${it.name}进站") }
        if (state.index < 0 || state.remaining <= 2) {
            stationEntry(body, leg, state.index >= 0, if (state.index < 0) leg.entrance else state.line.exit)
        }
        if (state.remainingAfter > 0) {
            body.add(label("全程还需乘坐 ${state.remaining + state.remainingAfter} 站", 14, accent, true))
            body.gap()
        }
        body.add(row().apply {
            if (state.index > 0 || trip.transit.lines.first() !== state.line) {
                add(button("上一站") { command(RideService.PREVIOUS) }, 0, WRAP, 1f)
                gap()
            }
            if (!trip.finished) add(button(forward, primary = true) { command(RideService.NEXT) }, 0, WRAP, 1f)
            gap()
            add(button(if (trip.finished) "完成" else "结束", danger = !trip.finished, primary = trip.finished) { confirmStop() }, WRAP)
        })
        if (state.line.count in 1..1000) {
            body.add(button("校正当前站", plain = true) {
                val index = trip.transit.lines.indexOf(state.line)
                val names = (0..state.line.count).map { state.line.name(it) }.toTypedArray()
                AlertDialog.Builder(dialogContext()).setTitle(leg.boarding)
                    .setSingleChoiceItems(names, state.index) { dialog, stop ->
                        dialog.dismiss()
                        if (app.ride === trip) startService(Intent(host, RideService::class.java)
                            .setAction(RideService.CONFIRM).putExtra("line", index).putExtra("stop", stop))
                    }.setNegativeButton("取消", null).show().styleDialog()
            })
        }
        if (!state.finished) {
            val location = when {
                state.line.points.isEmpty() -> "该线路缺少途经站坐标，请手动校正"
                !precise() -> "仅获大致位置，可在系统设置中开启精确位置"
                state.index < 0 || state.status == "上次确认" -> "等待定位，信号弱时可手动校正"
                else -> "按定位自动更新，可手动校正"
            }
            body.note(location + " · " + app.speechStatus)
        }
        notificationControls(body)
        RoadOverlay()
    }

    private fun etaText(minutes: Int): String {
        val eta = Date(System.currentTimeMillis() + minutes.coerceAtLeast(1) * 60_000L)
        return "预计 " + SimpleDateFormat("HH:mm", Locale.CHINA).format(eta) + " 到达"
    }

    private fun roadContent(body: LinearLayout, trip: Navigation, road: RoadTracker, topMode: Boolean): RoadOverlay = with(host) {
        val state = road.state
        displayedAction = state.action
        displayedStatus = trip.replanStatus
        displayedGuide = state.laneDiagram
        displayedJunction = state.junction
        val next = trip.nextLine
        val title = when {
            trip.journey.walkSource == WalkSource.DIRECT -> "直线指引"
            trip.journey.walkSource == WalkSource.LOCAL -> "离线${road.mode.label}"
            road.mode.vehicle -> road.mode.label + "导航"
            next != null -> "步行至${road.target}"
            else -> "步行导航"
        }
        val maneuver = state.action.substringBefore('，')
        val icon = when {
            state.phase == RoadPhase.ARRIVED -> Icon.Check
            state.phase == RoadPhase.OFF_ROUTE -> Icon.Route
            state.phase == RoadPhase.WAITING -> Icon.Locate
            state.nextPoint == null -> Icon.Walk
            state.action.startsWith("到达") || state.action.startsWith("抵达") -> Icon.Pin
            "左" in maneuver -> Icon.TurnLeft
            "右" in maneuver -> Icon.TurnRight
            "掉头" in maneuver -> Icon.UTurn
            else -> Icon.Straight
        }

        val prompt = label("", if (topMode) 22 else 21, if (topMode) Color.WHITE else accent, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val detail = label("", 14, if (topMode) 0xE6FFFFFF.toInt() else ink).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val laneLabel = state.laneDiagram?.let {
            label("", 12, if (topMode) 0xFFD9FAF0.toInt() else accent, true).oneLine()
        }
        val laneView = state.laneDiagram?.let { LaneView(host, it, road.leg.path) }
        if (road.mode == RouteMode.DRIVE && state.laneDiagram == null) {
            val loading = host.driveLanes.loading(trip.journey)
            body.entry(Icon.Car, if (loading) "正在加载车道级导航…" else "加载车道级导航",
                if (loading) "正在匹配沿途车道数据" else "显示建议车道和所在车道估算") {
                if (!loading) host.driveLanes.request(trip.journey)
            }
        }

        val topBanner: View? = if (topMode) {
            col().apply {
                val r = dp(20).toFloat()
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        if (dark) 0xFF103732.toInt() else 0xFF005C4F.toInt(),
                        if (dark) 0xFF17453F.toInt() else 0xFF006E5E.toInt()
                    )
                ).apply {
                    cornerRadius = r
                    if (dark) setStroke(dp(1), border)
                }
                elevation = dp(8).toFloat()
                isClickable = true
                pad(14, 12)
                add(row().apply {
                    if (state.junction != null) {
                        add(JunctionView(host, state.junction, state.action, onBanner = true), dp(74), dp(74))
                    } else {
                        add(glyph(icon, Color.WHITE, 34).apply {
                            background = shape(0x22FFFFFF, 14)
                        }, dp(54), dp(54))
                    }
                    gap(12)
                    add(col().apply {
                        add(prompt)
                        gap(3)
                        add(detail)
                        if (laneLabel != null) {
                            gap(5)
                            add(laneLabel.apply {
                                background = shape(0x26FFFFFF, 7)
                                pad(7, 3)
                            }, WRAP)
                        }
                    }, 0, WRAP, 1f)
                })
                if (laneView != null) {
                    gap(9)
                    add(laneView, MATCH, dp(if (resources.configuration.screenHeightDp < 620) 82 else 115))
                    if (state.followingAdvice.isNotEmpty()) {
                        gap(5)
                        add(label(state.followingAdvice, 13, 0xFFE3FAF2.toInt(), true))
                    }
                }
            }
        } else {
            header(body, title)
            body.add(row().apply {
                background = shape(mint)
                pad(12)
                if (state.junction != null) {
                    add(JunctionView(host, state.junction, state.action), dp(82), dp(82))
                } else add(glyph(icon, accent, 34), dp(40), dp(48))
                gap(10)
                add(col().apply {
                    add(prompt)
                    gap(4)
                    add(detail)
                }, 0, WRAP, 1f)
            })
            if (laneLabel != null && laneView != null) {
                body.gap(6)
                body.add(laneLabel)
                body.gap(4)
                body.add(laneView, MATCH, dp(124))
                if (state.followingAdvice.isNotEmpty()) {
                    body.gap(4)
                    body.add(label(state.followingAdvice, 14, ink, true))
                }
            }
            null
        }

        // Floating Speedometer Badge (vehicle road modes in topMode)
        var speedValueLabel: TextView? = null
        val speedBadge: View? = if (topMode && road.mode.vehicle) {
            col().apply {
                background = shape(paper, 29, jade, 2.2f)
                elevation = dp(6).toFloat()
                gravity = Gravity.CENTER
                val num = label("0", 19, ink, true).apply { gravity = Gravity.CENTER }
                speedValueLabel = num
                add(num, WRAP)
                add(label("km/h", 9, secondary, true).apply { gravity = Gravity.CENTER }, WRAP)
                visibility = View.GONE
            }
        } else null

        // Floating Recenter Pill (when user pans freely during road navigation)
        val recenterPill: View? = if (topMode) {
            row().apply {
                background = shape(mint, 99, color(0x4D006F5F, 0x5571E6C8), 1.5f)
                elevation = dp(5).toFloat()
                pad(13, 9)
                minimumHeight = dp(40)
                add(glyph(Icon.Locate, accent, 17), dp(18), dp(18))
                gap(5)
                add(label("回到位置", 13, accent, true).oneLine(), WRAP)
                hit(99) { position.recenter() }
            }
        } else null

        val progress = TrafficProgressView(host, road.leg.traffic)
        val primaryMetric = label("", 20, ink, true).oneLine()
        val secondaryMetric = label("", 13, secondary, true).oneLine()
        val flowPill = label("", 11, accent, true).oneLine().apply {
            pad(7, 3)
            visibility = View.GONE
        }
        val speechLabel = label("", 12, secondary).oneLine()

        if (!trip.finished && road.leg.gateHint.isNotBlank()) body.note(road.leg.gateHint)
        if (next != null && next.direction.isNotBlank()) body.note(next.boarding)
        body.add(progress, MATCH, dp(16))
        body.gap(4)
        body.add(row().apply {
            add(primaryMetric, WRAP)
            gap(8)
            add(secondaryMetric, 0, WRAP, 1f)
        })
        body.gap(5)
        body.add(row().apply {
            add(flowPill, WRAP)
            add(glyph(Icon.Headphones, secondary, 14), dp(16), dp(16))
            gap(5)
            add(speechLabel, 0, WRAP, 1f)
        })
        body.gap(10)

        refreshRoad = {
            val live = road.state
            prompt.text = live.prompt
            laneLabel?.text = live.lanePrompt ?: "当前路段 · ${live.roadLayout?.lanes?.size} 车道"
            laneView?.update(live)
            if (laneView != null) {
                val status = when {
                    live.estimatedLane != null -> "估算从左第 ${live.estimatedLane} 车道"
                    live.roadLayout == null -> "所在车道未知"
                    (app.positions.last?.accuracy ?: Float.MAX_VALUE) > 1.2f -> "定位精度不足"
                    else -> "车道位置待确认"
                }
                laneView.status = status
            }
            detail.text = trip.replanStatus.ifBlank { live.instruction }
            progress.progressFraction = ((road.length - live.remaining).toFloat() / road.length.coerceAtLeast(1)).coerceIn(0f, 1f)
            when {
                trip.finished -> {
                    primaryMetric.text = "已到达目的地附近"
                    secondaryMetric.text = road.target
                }
                trip.journey.walkSource == WalkSource.DIRECT && live.phase == RoadPhase.MOVING -> {
                    primaryMetric.text = distance(live.remaining)
                    secondaryMetric.text = "直线距离 · ${road.target}"
                }
                next != null -> {
                    primaryMetric.text = distance(live.remaining)
                    secondaryMetric.text = "${next.from}上车 · ${next.title}"
                }
                live.phase != RoadPhase.MOVING -> {
                    primaryMetric.text = live.action
                    secondaryMetric.text = "目的地 · ${road.target}"
                }
                else -> {
                    val mins = road.minutes.coerceAtLeast(1)
                    primaryMetric.text = "$mins 分钟"
                    secondaryMetric.text = "${distance(live.remaining)} · ${etaText(mins)}"
                }
            }
            val speed = app.positions.last?.takeIf {
                road.mode.vehicle && live.phase == RoadPhase.MOVING && it.hasSpeed() && it.speed.isFinite()
            }?.speed
            val kmh = speed?.let { (it * 3.6).roundToInt() }
            if (speedBadge != null && speedValueLabel != null) {
                if (kmh != null) {
                    speedValueLabel!!.text = kmh.toString()
                    speedBadge.visibility = View.VISIBLE
                } else {
                    speedBadge.visibility = View.GONE
                }
            }
            val traffic = road.leg.traffic.firstOrNull { live.segment in it.start until it.end }
            if (traffic != null && live.phase == RoadPhase.MOVING) {
                val (bg, fg) = flowBadgeColors(traffic.flow)
                flowPill.text = "前方${traffic.flow.label}"
                flowPill.background = shape(bg, 7)
                flowPill.setTextColor(fg)
                flowPill.visibility = View.VISIBLE
                (flowPill.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(7)
            } else {
                flowPill.visibility = View.GONE
            }
            val paceInline = if (speedBadge == null && kmh != null) "$kmh km/h · " else ""
            speechLabel.text = paceInline + app.speechStatus
        }
        refreshRoad?.invoke()

        body.add(row().apply {
            add(button("全览", Icon.Route) { fitRoute() }, 0, WRAP, 1f)
            gap(8)
            val middle = when {
                trip.finished -> button("完成", primary = true) { command(RideService.STOP) }
                next != null -> button("我已上车", primary = true) { command(RideService.NEXT) }
                state.phase == RoadPhase.OFF_ROUTE && trip.transit == null && !trip.replanning ->
                    button("重新规划", primary = true) { command(RideService.REPLAN) }
                road.mode == RouteMode.DRIVE -> button("停车", Icon.Car) { parkingTools() }
                else -> button("跟随", Icon.Locate) { position.recenter() }
            }
            add(middle, 0, WRAP, 1f)
            if (!trip.finished) {
                gap(8)
                add(button("结束", danger = true) { confirmStop() }, WRAP)
            }
        })
        if (road.mode == RouteMode.DRIVE) {
            if (trip.liveDriving && state.phase == RoadPhase.MOVING && !trip.replanning) {
                body.entry(Icon.Route, "刷新路况并重新规划", "从当前位置出发 · ${trip.provider?.label}") {
                    if (store.queryProvider == trip.provider) command(RideService.TRAFFIC)
                    else toast("请先切换回${trip.provider?.label}地图服务")
                }
            }
            if (trip.finished) {
                body.add(button("记录停车位置", Icon.Car, plain = true) { saveParkedCar() })
            }
        }
        if (next != null) stationEntry(body, next, false, road.leg.entrance)
        if (trip.transit != null) body.add(button("查看乘车进度", plain = true) { command(RideService.PREVIOUS) })
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) notificationControls(body)
        RoadOverlay(topBanner, speedBadge, recenterPill)
    }

    private fun notificationControls(body: LinearLayout) = with(host) {
        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) {
            body.entry(Icon.Info, "开启导航通知") { notificationSettings(false) }
        } else if (Build.VERSION.SDK_INT >= 36 && !manager.canPostPromotedNotifications()) {
            body.entry(Icon.Info, "允许实时通知", "系统决定是否在状态栏显示") { notificationSettings(true) }
        }
    }
    private fun notificationSettings(promotion: Boolean) {
        val action = if (promotion && Build.VERSION.SDK_INT >= 36) Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS
            else Settings.ACTION_APP_NOTIFICATION_SETTINGS
        val settings = Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, host.packageName)
        runCatching { host.startActivity(settings) }.onFailure { host.toast("请在系统设置中打开方寸通知") }
    }
}
