package org.fangcun.map

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import kotlin.math.roundToInt
import androidx.activity.result.contract.ActivityResultContracts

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
                        displayedGuide == road.state.guide && refreshRoad != null) {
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
                        .setNegativeButton("仅看应用内提示") { _, _ -> launch() }.show()
                } else notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else launch()
        }
    }
    private fun launch() {
        val plan = requested ?: return
        requested = null
        if (!host.locatable() || host.journey !== plan || app.ride != null) return
        val trip = Navigation(plan, host.destination ?: return, host.plannedProvider, host.routePreference,
            host.prefs.getInt("advanceStops", 2), host.prefs.getInt("alertRadius", 0))
        if (trip.road == null && trip.transit == null) {
            host.toast("这条路线缺少道路轨迹，请重新规划")
            return
        }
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
    fun content(body: LinearLayout) = with(host) {
        val trip = app.ride ?: return@with
        val road = trip.road
        displayedRoad = road
        refreshRoad = null
        if (road != null) {
            roadContent(body, trip, road)
            return@with
        }
        val state = trip.transit?.state ?: return@with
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
        header(body, leg.title, button("结束导航", plain = true) { command(RideService.STOP) })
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
                    }.setNegativeButton("取消", null).show()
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
    }

    private fun roadContent(body: LinearLayout, trip: Navigation, road: RoadTracker) = with(host) {
        val state = road.state
        displayedAction = state.action
        displayedStatus = trip.replanStatus
        displayedGuide = state.guide
        displayedJunction = state.junction
        val next = trip.nextLine
        val title = when {
            road.mode.vehicle -> road.mode.label + "导航"
            next != null -> "步行至${road.target}"
            else -> "步行导航"
        }
        header(body, title,
            button("结束导航", plain = true) { command(RideService.STOP) })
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
        val prompt = label("", 21, accent, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        val detail = label("", 14, ink).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        val progress = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = road.length
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        val remaining = label("", 15, ink, true)
        val speech = label("", 13, secondary)
        body.add(row().apply {
            background = shape(mint)
            pad(12)
            if (state.junction != null) {
                add(JunctionView(host, state.junction, state.action), dp(88), dp(88))
            } else add(glyph(icon, accent, 34), dp(40), dp(48))
            gap(10)
            add(col().apply {
                add(prompt)
                gap(4)
                add(detail)
            }, 0, WRAP, 1f)
        })
        val laneLabel = state.guide?.let { label("", 14, accent, true) }
        val laneView = state.guide?.let { LaneView(host, it) }
        if (laneLabel != null && laneView != null) {
            body.gap(6)
            body.add(laneLabel)
            body.gap(4)
            body.add(laneView, MATCH, dp(78))
            if (state.followingAdvice.isNotEmpty()) {
                body.gap(4)
                body.add(label(state.followingAdvice, 14, ink, true))
            }
        }
        if (!trip.finished && road.leg.gateHint.isNotBlank()) body.note(road.leg.gateHint)
        if (next != null && next.direction.isNotBlank()) body.note(next.boarding)
        body.add(progress, MATCH, dp(18))
        body.add(remaining)
        body.gap(5)
        body.add(speech)
        body.gap()
        refreshRoad = {
            val live = road.state
            prompt.text = live.prompt
            laneLabel?.text = live.lanePrompt
            laneView?.distanceLeft = live.untilGuide
            detail.text = trip.replanStatus.ifBlank { live.instruction }
            progress.progress = (road.length - live.remaining).coerceAtLeast(0)
            remaining.text = when {
                trip.finished -> "已到达目的地附近"
                next != null -> "${distance(live.remaining)} · ${next.from}上车 · ${next.title}"
                live.phase != RoadPhase.MOVING -> "目的地 · ${road.target}"
                else -> "剩余 ${distance(live.remaining)}  ·  约 ${road.minutes.coerceAtLeast(1)} 分钟"
            }
            val speed = app.positions.last?.takeIf {
                road.mode.vehicle && live.phase == RoadPhase.MOVING && it.hasSpeed() && it.speed.isFinite()
            }?.speed
            val pace = if (speed != null) "${(speed * 3.6).roundToInt()} km/h  ·  " else ""
            val traffic = road.leg.traffic.firstOrNull { live.segment in it.start until it.end }
            val condition = if (traffic != null && live.phase == RoadPhase.MOVING) "${traffic.flow.label} · " else ""
            speech.text = pace + condition + app.speechStatus
        }
        refreshRoad?.invoke()
        body.add(row().apply {
            add(button("全程预览", Icon.Route) { fitRoute() }, 0, WRAP, 1f)
            gap()
            val control = when {
                trip.finished -> button("完成", primary = true) { command(RideService.STOP) }
                next != null -> button("我已上车", primary = true) { command(RideService.NEXT) }
                state.phase == RoadPhase.OFF_ROUTE && trip.transit == null && !trip.replanning ->
                    button("重新规划", primary = true) { command(RideService.REPLAN) }
                else -> button("跟随位置", Icon.Locate, true) { position.recenter() }
            }
            add(control, 0, WRAP, 1f)
        })
        if (road.mode == RouteMode.DRIVE) {
            if (trip.liveDriving && state.phase == RoadPhase.MOVING && !trip.replanning) {
                body.entry(Icon.Route, "刷新路况并重新规划", "从当前位置出发 · ${trip.provider?.label}") {
                    if (store.queryProvider == trip.provider) command(RideService.TRAFFIC)
                    else toast("请先切换回${trip.provider?.label}地图服务")
                }
            }
            body.add(button(if (trip.finished) "记录停车位置" else "停车与寻车", Icon.Car, plain = true) {
                if (trip.finished) saveParkedCar() else parkingTools()
            })
        }
        if (trip.transit != null) body.add(button("查看乘车进度", plain = true) { command(RideService.PREVIOUS) })
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) notificationControls(body)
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
