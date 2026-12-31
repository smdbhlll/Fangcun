package org.fangcun.map

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.doOnNextLayout
import kotlin.math.roundToInt

fun MainActivity.startPlanning(start: Place?, end: Place?, mode: RouteMode? = null, source: WalkSource? = null) {
    destinationRadius = 0
    val maps = app.walkingMaps
    val cities = app.cityMaps
    val offline = !tiles && store.provider == null
    val cityOffline = offline && (cities.graph != null || cities.busy)
    vehicleSource = if (source == WalkSource.LOCAL || cityOffline) WalkSource.LOCAL else WalkSource.ONLINE
    walkSource = source ?: if (cityOffline || offline && (maps.area != null || maps.busy)) WalkSource.LOCAL else WalkSource.ONLINE
    waitingForOrigin = start == null
    origin = start
    destination = end
    val saved = prefs.getString("routeMode", null)
    routeMode = mode ?: RouteMode.entries.firstOrNull { it.name == saved }
        ?: if (prefs.getBoolean("walking", false)) RouteMode.WALK else RouteMode.TRANSIT
    stack.add(Page.PLAN)
    calculate()
}

fun MainActivity.useLocatedOrigin() {
    if (page != Page.PLAN || !waitingForOrigin) return
    if (searchOrigin != null) calculate()
}

fun MainActivity.fitRoute() {
    val route = journey ?: return
    val endpoints = if (page == Page.PLAN || page == Page.DETAILS) listOfNotNull(origin?.point, destination?.point) else emptyList()
    val path = route.legs.flatMap { it.path } + endpoints
    stage.doOnNextLayout {
        if (journey === route) {
            position.preview()
            map.fit(path)
        }
    }
    stage.requestLayout()
}

private val MainActivity.needsBikeKey get() = routeMode == RouteMode.EBIKE &&
    store.queryProvider?.let { store.hasWebKey(it) } != true

fun MainActivity.calculate() {
    if (waitingForOrigin || origin?.isCurrentLocation == true) {
        origin = searchOrigin?.myLocation(origin?.city.orEmpty())
        waitingForOrigin = origin == null
    }
    resolvingWalk = null
    invalidateRoute()
    val token = routeRevision
    routeMessage = ""
    compact = false
    expanded.clear()
    chosen = 0
    plans = emptyList()
    routing = false
    editingEndpoints = origin == null || destination == null
    val start = origin
    val end = destination
    val data = network
    val mode = routeMode
    val source = roadSource
    val provider = if (source == WalkSource.ONLINE) store.queryProvider else null
    plannedProvider = provider
    val roads = if (source == WalkSource.LOCAL) app.offlineRoads(mode) else null
    plannedRoads = roads
    val avoidSteps = mode == RouteMode.WALK && prefs.getBoolean("avoidSteps", false)
    val saved = prefs.getString("preference_$mode", null)
    val preference = if (roads != null && mode == RouteMode.WALK) RoutePreference.SHORT else
        mode.preferences.firstOrNull { it.name == saved && (it != RoutePreference.AVOID || provider != null) } ?: RoutePreference.DEFAULT
    routePreference = preference
    val region = start?.resolvedRegion(data?.regions)?.city.orEmpty().ifBlank { end?.city.orEmpty() }.ifBlank { city }
    when {
        needsBikeKey || start == null || end == null -> routeMessage = ""
        roads != null && !roads.available -> routeMessage = when {
            app.cityMaps.busy || mode == RouteMode.WALK && app.walkingMaps.busy -> "正在读取离线路网…"
            mode == RouteMode.WALK -> "请先下载城市离线地图或起终点附近的步行路网"
            else -> "请先下载城市离线地图"
        }
        start.point.distanceTo(end.point) < 20 -> routeMessage = "起终点很近，请重新选点"
        provider == null && mode == RouteMode.TRANSIT && data == null -> routeMessage = "正在载入离线交通数据…"
        else -> routing = true
    }
    render()
    if (!routing || start == null || end == null) return
    routeRequest = worker.submit {
        val result = runCatching {
            when {
                source == WalkSource.DIRECT -> listOf(directWalk(start, end))
                roads != null -> listOf(roads.route(start, end, mode, preference, avoidSteps))
                mode != RouteMode.TRANSIT -> store.roadRoutes(provider, start, end, mode, preference)
                provider != null -> store.online(provider).routes(start, end, region, mode, preference)
                else -> data!!.routes(start, end, preference)
            }
        }
        runOnUiThread {
            if (isDestroyed || routeRevision != token) return@runOnUiThread
            val cooldown = result.exceptionOrNull() as? Osrm.Cooldown
            if (cooldown != null) {
                stage.postDelayed({
                    if (isDestroyed || routeRevision != token) return@postDelayed
                    if (page == Page.PLAN) calculate() else {
                        routing = false
                        routeMessage = "请重新查询路线"
                    }
                }, cooldown.delayMillis)
                return@runOnUiThread
            }
            routing = false
            plans = result.getOrDefault(emptyList()).filter { it.legs.isNotEmpty() }
            editingEndpoints = plans.isEmpty() && (origin == null || destination == null)
            if (plans.isEmpty()) routeMessage = result.exceptionOrNull()?.message ?: if (provider == null && mode == RouteMode.TRANSIT)
                "内置线路未找到换乘方案，可改用其他出行方式或在线服务。" else "没有找到路线，请调整起终点。"
            if (page == Page.PLAN) {
                render()
                fitRoute()
            }
        }
    }
}

private fun MainActivity.summary(plan: Journey) = if (plan.walkSource == WalkSource.DIRECT) {
    val leg = plan.legs.single()
    val start = leg.path.first()
    val end = leg.path.last()
    "向${start.directionTo(end)} · 方位 ${start.bearingTo(end).roundToInt() % 360}° · 直线 ${distance(leg.meters)}"
} else listOfNotNull(
    if (plan.minutes > 0) "约 ${plan.minutes} 分钟" else null,
    when {
        plan.mode.vehicle -> distance(plan.legs.single().meters)
        plan.transfers > 0 -> "换乘 ${plan.transfers} 次"
        routeMode == RouteMode.TRANSIT -> "直达"
        else -> null
    },
    if (plan.walkingMeters > 0) "步行 " + distance(plan.walkingMeters) else null,
    plan.fare.ifBlank { null }
).joinToString("  ·  ")

private fun MainActivity.compactBar(body: LinearLayout): Boolean {
    val route = journey ?: return false
    if (!compact || wide) return false
    val caption = if (route.minutes > 0) "约 ${route.minutes} 分钟" else summary(route)
    body.add(button("展开路线   ·   $caption", Icon.Route) { toggleCompact() })
    planFooter(body)
    return true
}

private fun MainActivity.editArrivalRadius() {
    val radii = listOf(0, 50, 100, 300, 500, 1000, 2000)
    val labels = radii.map { if (it == 0) "关闭" else distance(it) }
    AlertDialog.Builder(dialogContext()).setTitle("进入目的地范围时提醒一次")
        .setSingleChoiceItems(labels.toTypedArray(), radii.indexOf(destinationRadius)) { dialog, index ->
            destinationRadius = radii[index]
            dialog.dismiss()
            render()
        }.setNegativeButton("取消", null).show().styleDialog()
}

private fun MainActivity.minimize() = if (wide || plans.isEmpty()) null else
    button("看全图", plain = true) { toggleCompact() }.apply { pad(8, 0) }

private fun MainActivity.selectMode(mode: RouteMode) {
    routeMode = mode
    prefs.edit().apply {
        putString("routeMode", mode.name)
        if (mode.cycling) putBoolean("electricBike", mode == RouteMode.EBIKE)
    }.apply()
    calculate()
}

private fun MainActivity.selectPreference(preference: RoutePreference) {
    if (preference == routePreference) return
    prefs.edit().putString("preference_$routeMode", preference.name).apply()
    calculate()
}

private fun MainActivity.routeOptions(body: LinearLayout) {
    val bike = when {
        routeMode.cycling -> routeMode
        vehicleSource == WalkSource.LOCAL -> RouteMode.BIKE
        prefs.getBoolean("electricBike", false) -> RouteMode.EBIKE
        else -> RouteMode.BIKE
    }
    val modes = listOf(RouteMode.TRANSIT, RouteMode.WALK, bike, RouteMode.DRIVE)
    body.options(listOf("公交地铁", "步行", "骑行", "驾车"), modes.indexOf(routeMode)) { selectMode(modes[it]) }
    body.gap(6)
    if (routeMode == RouteMode.WALK || routeMode == RouteMode.DRIVE || routeMode == RouteMode.BIKE) {
        val sources = if (routeMode == RouteMode.WALK) WalkSource.entries else listOf(WalkSource.ONLINE, WalkSource.LOCAL)
        body.options(sources.map { it.label }, sources.indexOf(roadSource)) {
            val source = sources[it]
            walkSource = source
            if (source != WalkSource.DIRECT) vehicleSource = source
            calculate()
        }
        if (roadSource == WalkSource.DIRECT) return
        body.gap(6)
        if (routeMode == RouteMode.WALK && roadSource == WalkSource.LOCAL) {
            body.options(listOf("最短步道", "避开台阶"), if (prefs.getBoolean("avoidSteps", false)) 1 else 0) {
                prefs.edit().putBoolean("avoidSteps", it == 1).apply()
                calculate()
            }
            return
        }
    }
    val choices = routeMode.preferences.filter { it != RoutePreference.AVOID || plannedProvider != null }
    val labels = choices.map { it.label }
    val selected = choices.indexOf(routePreference)
    if (!routeMode.cycling) {
        body.options(labels, selected) { selectPreference(choices[it]) }
        return
    }
    val bikes = listOf(RouteMode.BIKE, RouteMode.EBIKE)
    body.add(row().apply {
        add(col().apply {
            options(bikes.map { it.label }, bikes.indexOf(routeMode)) { selectMode(bikes[it]) }
        }, 0, WRAP, 1f)
        gap(8)
        add(button(routePreference.label, Icon.Settings) {
            AlertDialog.Builder(dialogContext()).setTitle("${routeMode.label}路线偏好")
                .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                    dialog.dismiss()
                    selectPreference(choices[index])
                }.setNegativeButton("取消", null).show().styleDialog()
        }.apply { contentDescription = "路线偏好，${routePreference.label}" }, WRAP)
    })
}

private fun routeTitles(plans: List<Journey>): List<String> {
    val roads = plans.map { plan ->
        plan.legs.singleOrNull()?.steps.orEmpty().map { it.road }.filter { it.isNotBlank() }.distinct()
    }
    val occurrences = roads.flatten().groupingBy { it }.eachCount()
    return plans.mapIndexed { index, plan ->
        if (plan.mode == RouteMode.TRANSIT) {
            plan.legs.filter { it.mode.transit }.joinToString("  ›  ") { it.title }
        } else {
            // Routes often share the first few streets. Prefer names that distinguish them.
            val names = roads[index].filter { occurrences[it] == 1 }.ifEmpty { roads[index] }
            when {
                plan.walkSource == WalkSource.DIRECT -> "直线指引"
                names.isNotEmpty() -> "途经 " + names.take(2).joinToString("、")
                plan.mode == RouteMode.WALK -> "全程步行"
                else -> plan.legs.single().title
            }
        }
    }
}

private fun stepIcon(step: String) = when {
    "掉头" in step -> Icon.UTurn
    "左" in step -> Icon.TurnLeft
    "右" in step -> Icon.TurnRight
    "到达" in step || "抵达" in step -> Icon.Pin
    else -> Icon.Straight
}

private fun MainActivity.transitBadges(plan: Journey): View {
    val legs = plan.legs.filter { it.mode.transit }
    val strip = row()
    val shown = legs.take(3)
    shown.forEachIndexed { idx, leg ->
        if (idx > 0) {
            strip.add(label(" › ", 13, secondary, true), WRAP)
        }
        val bg = when {
            leg.color != 0 -> withAlpha(leg.color, 255)
            leg.mode == Mode.BUS -> 0xFFDA792A.toInt()
            else -> jade
        }
        val shortName = leg.title.removePrefix("地铁")
        strip.add(label(shortName, 12, Color.WHITE, true).oneLine().apply {
            background = shape(bg, 6)
            pad(7, 3)
            maxWidth = dp(112)
        }, WRAP)
    }
    if (legs.size > shown.size) {
        strip.gap(4)
        strip.add(label("+${legs.size - shown.size}", 12, secondary, true), WRAP)
    } else if (plan.transfers == 0 && legs.isNotEmpty()) {
        strip.gap(6)
        strip.add(label("直达", 11, accent, true), WRAP)
    }
    return strip
}

fun MainActivity.planFooter(container: LinearLayout) {
    val route = journey ?: return
    if (needsBikeKey) return
    val baseTitle = when {
        app.ride != null -> "返回导航"
        route.walkSource == WalkSource.DIRECT -> "开始直线指引"
        route.mode.vehicle -> "开始${route.mode.label}导航"
        route.legs.all { it.mode == Mode.WALK } -> "开始步行导航"
        else -> "开始乘车导航"
    }
    val ctaTitle = if (app.ride == null && route.minutes > 0) "$baseTitle（${route.minutes}分钟）" else baseTitle
    container.gap(6)
    container.add(View(this).apply { setBackgroundColor(border) }, MATCH, dp(1))
    container.gap(8)
    container.add(row().apply {
        if (routeMode == RouteMode.TRANSIT) {
            add(col().apply {
                background = shape(mint, 13)
                gravity = Gravity.CENTER
                pad(10, 6)
                minimumHeight = dp(46)
                add(label("下车提醒", 12, accent, true).oneLine(), WRAP)
                add(label(alertSummary().substringBefore(" · "), 10, secondary).oneLine(), WRAP)
                hit(13) { rideAlerts() }
            }, WRAP)
            gap(8)
        }
        if (app.ride == null && routeMode != RouteMode.TRANSIT) {
            add(button(if (destinationRadius == 0) "到达提醒" else distance(destinationRadius), plain = true) {
                editArrivalRadius()
            }, WRAP)
            gap(4)
        }
        add(button(ctaTitle, Icon.Compass, primary = true) { rides.begin(route) }, 0, WRAP, 1f)
    })
}

fun MainActivity.planContent(body: LinearLayout) {
    if (compactBar(body)) return
    val serviceCaption = when {
        roadSource != WalkSource.ONLINE -> roadSource.label
        needsBikeKey -> "电动车"
        plannedProvider != null -> plannedProvider!!.label
        routeMode == RouteMode.TRANSIT -> "离线估算"
        else -> "OSRM"
    }
    val compactEndpoints = plans.isNotEmpty() && !editingEndpoints && origin != null && destination != null
    if (compactEndpoints) {
        body.add(row().apply {
            add(row().apply {
                background = shape(soft, 14)
                pad(10, 7)
                minimumHeight = dp(42)
                add(glyph(Icon.Dot, accent, 14), dp(16), dp(18))
                gap(4)
                add(label(origin!!.name, 14, ink, true).oneLine(), 0, WRAP, 1f)
                add(label(" → ", 13, secondary), WRAP)
                add(glyph(Icon.Dot, coral, 14), dp(16), dp(18))
                gap(4)
                add(label(destination!!.name, 14, ink, true).oneLine(), 0, WRAP, 1f)
                gap(4)
                add(iconButton(Icon.Swap, "交换起终点", accent) {
                    waitingForOrigin = false
                    val temp = origin
                    origin = destination
                    destination = temp
                    calculate()
                }, dp(34), dp(34))
                hit(14) { editingEndpoints = true; render() }
            }, 0, WRAP, 1f)
            gap(4)
            add(iconButton(if (stack.size > 2) Icon.Back else Icon.Close, "返回") { back() }, dp(38), dp(42))
        })
    } else {
        val headerAction = if (plans.isNotEmpty() && editingEndpoints) {
            button("收起", plain = true) { editingEndpoints = false; render() }.apply { pad(8, 0) }
        } else minimize()
        header(body, "路线 · $serviceCaption", headerAction)
        body.add(row().apply {
            background = shape(soft, 16)
            pad(8, 2)
            val fields = col()
            for ((target, place) in listOf(Field.START to origin, Field.END to destination)) {
                val start = target == Field.START
                fields.add(row().apply {
                    add(glyph(Icon.Dot, if (start) accent else coral, 19), dp(28), dp(32))
                    val hint = if (start) "选择起点" else "选择终点"
                    add(label(place?.name ?: hint, 16, if (place != null) ink else secondary, place != null).oneLine(), 0, WRAP, 1f)
                    hit(12) { search(target) }
                }, MATCH, dp(44))
                if (start) fields.add(View(context).apply { setBackgroundColor(0x2075938A) }, MATCH, dp(1))
            }
            add(fields, 0, WRAP, 1f)
            add(iconButton(Icon.Swap, "交换起终点", accent) {
                waitingForOrigin = false
                val temp = origin
                origin = destination
                destination = temp
                calculate()
            }, dp(44), dp(54))
        })
    }
    body.gap(8)
    routeOptions(body)
    if (needsBikeKey) {
        body.note("电动自行车路线需要高德、百度或腾讯的 Web 服务密钥。")
        body.add(button("设置地图服务", Icon.Settings) { show(Page.SETTINGS) })
        if (Provider.entries.any(store::hasWebKey)) body.entry(Icon.Layers, "切换地图服务") { switchProvider() }
        return
    }
    if (routePreference == RoutePreference.AVOID) {
        body.note("避拥堵导航每 3 分钟将当前位置和终点发送至${plannedProvider?.label}，按最新推荐路线调整。")
    }
    if (routing) body.loadingNote("正在规划路线…")
    if (routeMessage.isNotBlank()) {
        body.note(routeMessage)
        if (store.queryProvider != null || routeMode != RouteMode.TRANSIT) body.add(button("重新查询") { calculate() })
    }
    if (origin == null || destination == null) {
        if (origin == null) body.entry(Icon.Locate, "用我的位置出发") { field = Field.START; locate(true) }
        store.history.firstOrNull { it.point != origin?.point && it.point != destination?.point }?.let { p ->
            body.entry(Icon.Clock, p.name, "最近搜索 · ${p.city}") {
                field = if (destination == null) Field.END else Field.START
                choose(p)
            }
        }
    }
    val titles = routeTitles(plans)
    plans.forEachIndexed { index, plan ->
        val selected = index == chosen
        body.gap(8)
        val card = col().apply {
            background = if (selected) shape(mint, 14, color(0x52006F5F, 0x5571E6C8), 1.5f) else shape(soft, 14)
            pad(12, 10)
            isSelected = selected
            add(row().apply {
                if (plan.mode == RouteMode.TRANSIT && plan.legs.any { it.mode.transit }) {
                    add(transitBadges(plan), 0, WRAP, 1f)
                } else {
                    add(label(titles[index], 15, if (selected) accent else ink, true).oneLine(), 0, WRAP, 1f)
                }
                gap(8)
                add(label(if (selected) "详情 ›" else "切换预览", 12, if (selected) accent else secondary, selected).oneLine(), WRAP)
            })
            gap(5)
            add(label(summary(plan), 13, secondary))
            if (plan.driving) trafficSummary(this, plan.legs.single())
            hit(14) {
                if (selected) {
                    expanded.clear()
                    show(Page.DETAILS)
                    fitRoute()
                } else {
                    chosen = index
                    expanded.clear()
                    render()
                    fitRoute()
                }
            }
        }
        body.add(card)
    }
    if (routeMode == RouteMode.TRANSIT && plans.isNotEmpty() && app.ride == null) {
        body.entry(Icon.Pin, "到达提醒", end = if (destinationRadius == 0) "关闭" else distance(destinationRadius)) {
            editArrivalRadius()
        }
    }
    if (routeMode == RouteMode.DRIVE && destination != null) {
        journey?.let { driveLanes.entry(body, it) }
        body.entry(Icon.Car, "终点附近停车场", "选择停车场作为驾车终点") {
            destination?.let { findParking(it.point, asDestination = true) }
        }
    }
    if (roadSource == WalkSource.ONLINE && plans.size == 1 && routePreference != RoutePreference.DEFAULT) body.note("当前仅有一条可选路线。")
    if (plans.isNotEmpty() && plans[chosen].note.isNotBlank()) body.note(plans[chosen].note)
    if (roadSource == WalkSource.DIRECT) return
    if (roadSource == WalkSource.LOCAL) {
        cityEntry(body)
        if (routeMode == RouteMode.WALK) offlineEntry(body)
        return
    }
    val service = store.queryProvider?.label ?: if (routeMode == RouteMode.TRANSIT) "离线换乘" else "OSRM 在线${routeMode.label}"
    val info = when {
        store.queryProvider != null -> "在线查询"
        routeMode != RouteMode.TRANSIT -> "起终点发送至 FOSSGIS"
        else -> "内置轨道交通及部分地面公交"
    }
    body.entry(Icon.Layers, service, info, "切换 SDK") { switchProvider() }
    val from = origin
    val to = destination
    if (!routeMode.cycling && from != null && to != null) body.entry(Icon.Link, "用${store.external.label}地图查看", "打开外部路线规划") {
        open(routeUri(store.external, from, to, city, routeMode))
    }
}

private fun Leg.text(): String {
    val head = if (mode.transit) title else "$title " + distance(meters)
    val dir = when {
        direction.isBlank() -> ""
        direction.endsWith("方向") || "下一站" in direction -> direction
        else -> "$direction 方向"
    }
    return listOf(head, dir, if (stopCount > 0) "$stopCount 站" else "", if (minutes > 0) "$minutes 分钟" else "")
        .filter { it.isNotBlank() }.joinToString(" · ")
}

fun MainActivity.detailsContent(body: LinearLayout) {
    val plan = journey ?: return
    if (compactBar(body)) return
    val title = when {
        plan.walkSource == WalkSource.DIRECT -> "直线指引"
        routeMode == RouteMode.TRANSIT -> "换乘详情"
        else -> routeMode.label + "路线"
    }
    header(body, title, minimize())
    body.add(label(summary(plan), 15, accent, true))
    planFooter(body)
    if (plan.driving) {
        trafficSummary(body, plan.legs.single())
        driveLanes.entry(body, plan)
    }
    if (plan.note.isNotBlank()) body.note(plan.note)
    body.gap(6)
    for ((index, leg) in plan.legs.withIndex()) {
        val walk = leg.mode == Mode.WALK
        val tone = when {
            walk -> color(0x3566B5, 0x88BBFF)
            leg.color == 0 -> jade
            else -> leg.color
        }
        val item = row().apply { gravity = Gravity.TOP }
        item.add(col().apply {
            val icon = when (leg.mode) {
                Mode.WALK -> Icon.Walk
                Mode.DRIVE -> Icon.Car
                Mode.BIKE, Mode.EBIKE -> Icon.Bike
                Mode.BUS -> Icon.Bus
                else -> Icon.Metro
            }
            add(glyph(icon, android.graphics.Color.WHITE, 18).apply { background = shape(tone, 11) }, dp(31), dp(31))
            if (index < plan.legs.lastIndex) add(View(context).apply { setBackgroundColor(tone) }, dp(3), 0, 1f)
            gravity = Gravity.CENTER_HORIZONTAL
        }, dp(32), MATCH)
        item.gap(12)
        val info = col().apply {
            val previous = plan.legs.getOrNull(index - 1)
            val transfer = previous != null && previous.mode.transit && previous.to == leg.from
            val action = when {
                !transfer -> ""
                walk -> "  下车"
                else -> "  换乘"
            }
            if (leg.from.isNotBlank()) add(label(leg.from + action, 17, ink, true))
            gap(4)
            add(label(leg.text(), 15, if (walk) secondary else accent, !walk))
            if (transfer && !walk && previous?.mode == Mode.METRO && leg.mode == Mode.METRO) {
                note(if (plan.source == "离线换乘") "跟随站内换乘标识 · 预留约 2 分钟" else "跟随站内换乘标识")
            }
            if (leg.mode == Mode.METRO) {
                stationEntry(this, leg, false, previous?.entrance ?: leg.entrance)
                stationEntry(this, leg, true, plan.legs.getOrNull(index + 1)?.exit ?: leg.exit)
            }
            for (gate in listOfNotNull(leg.exit, leg.entrance)) {
                val point = gate.point ?: continue
                val verb = if (gate == leg.entrance) "进站" else "出站"
                entry(Icon.Pin, "${gate.name} · $verb", end = "地图定位") {
                    position.pan()
                    map.move(point, 17.5)
                }
            }
            if (plan.walkSource != WalkSource.DIRECT && leg.straightLine && leg.walkStart.distanceTo(leg.walkEnd) >= 20) {
                val caption = if (resolvingWalk === leg) "查询步行道路中…" else "按道路规划这段步行"
                entry(Icon.Walk, caption, "向 OSRM 发送本段起终点") { refineWalk(plan, index) }
                if (app.offlineRoads(RouteMode.WALK).available) {
                    entry(Icon.Walk, "使用离线路网接驳") { refineWalk(plan, index, true) }
                }
            }
            if (leg.instructions.isNotEmpty()) {
                val collapsible = leg.instructions.size > 5
                val stepKey = -1 - index
                val stepsBox = col().apply {
                    for (step in leg.instructions) {
                        gap(5)
                        add(row().apply {
                            gravity = Gravity.TOP
                            add(glyph(stepIcon(step), accent, 15), dp(18), dp(20))
                            gap(6)
                            add(label(step, 14, secondary), 0, WRAP, 1f)
                        })
                    }
                }
                if (collapsible) {
                    val visible = stepKey in expanded
                    val toggle = label(if (visible) "收起路线指引  ⌃" else "查看全部 ${leg.instructions.size} 步指引  ﹀", 14, accent, true)
                    stepsBox.visibility = if (visible) View.VISIBLE else View.GONE
                    toggle.hit(10) {
                        if (!expanded.add(stepKey)) expanded.remove(stepKey)
                        stepsBox.visibility = if (stepKey in expanded) View.VISIBLE else View.GONE
                        toggle.text = if (stepKey in expanded) "收起路线指引  ⌃" else "查看全部 ${leg.instructions.size} 步指引  ﹀"
                    }
                    add(toggle, MATCH, dp(40))
                }
                add(stepsBox)
            }
            if (leg.stops.isNotEmpty()) {
                val visible = index in expanded
                val toggle = label(if (visible) "收起途经站  ⌃" else "查看途经站  ﹀", 14, accent, true)
                val stops = label(leg.stops.joinToString("  →  "), 14, secondary)
                stops.visibility = if (visible) View.VISIBLE else View.GONE
                toggle.hit {
                    if (!expanded.add(index)) expanded.remove(index)
                    stops.visibility = if (index in expanded) View.VISIBLE else View.GONE
                    toggle.text = if (index in expanded) "收起途经站  ⌃" else "查看途经站  ﹀"
                }
                add(toggle, MATCH, dp(42))
                add(stops)
            }
            if (leg.to.isNotBlank() && leg.to != plan.legs.getOrNull(index + 1)?.from) {
                gap(5)
                add(label(leg.to + if (leg.mode.transit) "  下车" else "", 15, ink, true))
            }
            gap(18)
        }
        item.add(info, 0, WRAP, 1f)
        if (leg.path.isNotEmpty()) item.hit { map.fit(leg.path) }
        body.add(item)
    }
    body.add(label("到达 · ${destination?.name}", 17, ink, true))
    body.note(plan.source)
    body.add(row().apply {
        add(button("全程预览", Icon.Route) { if (wide) fitRoute() else toggleCompact() }, 0, WRAP, 1f)
        gap()
        add(button("分享路线", Icon.Share, primary = true) {
            val itinerary = buildString {
                appendLine("${origin?.name} → ${destination?.name}")
                appendLine(summary(plan))
                for (leg in plan.legs) {
                    val stationNames = listOf(leg.from, leg.to).filter { it.isNotBlank() }.joinToString(" → ")
                    if (stationNames.isNotEmpty()) append("$stationNames   ")
                    appendLine(leg.text())
                    leg.instructions.forEach { appendLine(it) }
                }
                appendLine(plan.note)
                append("方寸 · ${plan.source}")
                if (plan.walkSource == WalkSource.LOCAL || plan.walkSource == WalkSource.ONLINE && plannedProvider == null) {
                    append(" · © OpenStreetMap 贡献者")
                }
            }
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, itinerary)
            startActivity(Intent.createChooser(send, "分享路线"))
        }, 0, WRAP, 1f)
    })
    if (plan.source.contains("OSRM")) body.entry(Icon.Link, "© OpenStreetMap 贡献者", "反馈地图问题") {
        open(Uri.parse("https://www.openstreetmap.org/fixthemap"))
    }
}
