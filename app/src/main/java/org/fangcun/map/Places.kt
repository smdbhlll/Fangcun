package org.fangcun.map

import android.content.Intent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged

fun MainActivity.search(target: Field) {
    field = target
    query = ""
    show(Page.SEARCH)
}

fun MainActivity.select(place: Place) {
    selected = place
    if (page == Page.SEARCH) stack.removeAt(stack.lastIndex)
    show(Page.PLACE)
    val gates = network?.gatesAt(place.point).orEmpty()
    if (gates.isEmpty()) map.move(place.point, maxOf(map.zoom, 15.0))
    else map.fit(gates.mapNotNull { it.point } + place.point)
}

fun MainActivity.choose(place: Place) {
    if (page == Page.CITY) {
        position.pan()
        show(Page.HOME)
        map.move(place.point, 12.3)
        return
    }
    if (!place.isCurrentLocation) store.remember(place)
    while (page == Page.SEARCH || page == Page.PICK) stack.removeAt(stack.lastIndex)
    when (field) {
        Field.PLACE -> return select(place)
        Field.START -> {
            waitingForOrigin = false
            origin = place
        }
        Field.END -> destination = place
    }
    calculate()
}

private fun placeIcon(p: Place) = when {
    p.detail.startsWith("地铁") -> Icon.Metro
    p.detail.startsWith("公交") -> Icon.Bus
    else -> Icon.Pin
}

private fun parseCoordinate(value: String): Place? {
    val parts = value.trim().split(Regex("[，,\\s]+"))
    if (parts.size != 2) return null
    val lat = parts[0].toDoubleOrNull() ?: return null
    val lon = parts[1].toDoubleOrNull() ?: return null
    if (lat !in -85.0..85.0 || lon !in -180.0..180.0) return null
    return Place("坐标选点", Point(lat, lon), detail = Point(lat, lon).coords())
}

fun MainActivity.fieldView(prompt: String) = EditText(this).apply {
    setTextColor(ink)
    setHintTextColor(secondary)
    hint = prompt
    textSize = 16f
    setSingleLine()
    background = shape(soft)
    pad(12, 8)
    minimumHeight = dp(48)
    imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
}

fun MainActivity.searchContent(content: LinearLayout, body: LinearLayout) {
    val cities = page == Page.CITY
    val provider = store.queryProvider?.takeUnless { cities || field != Field.PLACE && roadSource == WalkSource.LOCAL }
    val prompt = when {
        cities -> "选择离线城市"
        field == Field.START -> "输入起点"
        field == Field.END -> "输入终点"
        provider != null -> "搜索地点 · ${provider.label}"
        else -> "地点、坐标或地图链接"
    }
    val edit = fieldView(prompt)
    edit.setText(query)
    edit.setSelection(query.length)
    fun actionLabel() = if (edit.text.isEmpty()) "关闭搜索" else "清空输入"
    val close = iconButton(Icon.Close, actionLabel(), secondary) {
        if (edit.text.isEmpty()) {
            back()
        } else {
            edit.text.clear()
            edit.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    content.add(row().apply {
        add(iconButton(Icon.Back, "返回") { back() }, dp(38), dp(48))
        add(edit, 0, WRAP, 1f)
        add(close, dp(48), dp(48))
    })
    content.gap(6)
    var lastOrigin = searchOrigin
    var onlineStarted = false
    var onlineResults: List<Place>? = null
    var onlineError: String? = null
    var lastData = network
    fun showResults(places: List<Place>, online: Boolean, error: String? = null) {
        body.removeAllViews()
        val here = searchOrigin
        val center = here ?: map.center
        val reference = if (here == null) "地图中心" else "我的位置"
        if (error != null) body.note(error)
        if (query.isBlank() && !cities) {
            body.add(row().apply {
                add(button("我的位置", Icon.Locate) { locate(true) }, 0, WRAP, 1f)
                gap()
                add(button("地图选点", Icon.Pin) { show(Page.PICK) }, 0, WRAP, 1f)
            })
            if (store.favorites.isNotEmpty()) {
                body.note("我的收藏")
                store.favorites.take(6).forEach { p -> body.entry(p.marker.icon, p.name, p.marker.group.ifBlank { p.detail }, p.city, iconColor = p.marker.color) { choose(p) } }
            }
            if (store.history.isNotEmpty()) {
                body.add(row().apply {
                    add(label("最近搜索", 13, secondary), 0, WRAP, 1f)
                    add(button("清空", plain = true) { store.remember(null); render() }, WRAP)
                })
                store.history.take(5).forEach { p -> body.entry(Icon.Clock, p.name, p.detail, p.city) { choose(p) } }
            }
        }
        val source = when {
            cities -> "内置轨道交通 · ${places.size} 座城市"
            online && query.isBlank() -> "${provider?.label}附近站点"
            online -> "${provider?.label}在线搜索"
            query.isBlank() -> "附近站点"
            else -> "本地结果"
        }
        if (here == null) {
            body.add(row().apply {
                add(label("距地图中心", 13, secondary), 0, WRAP, 1f)
                add(button("按我的位置排序", Icon.Locate, plain = true) { locate(false) }, WRAP)
            })
        } else if (places.isNotEmpty()) body.note("$source  ·  距$reference")
        if (places.isEmpty() && error == null) when {
            online && onlineResults == null -> body.loadingNote("正在查询${provider?.label}附近站点…")
            !online && network == null -> body.loadingNote("正在载入车站…")
            query.isBlank() && !cities -> body.note("附近没有找到站点")
            else -> body.note("没有匹配的地点")
        }
        places.forEach { p ->
            val area = if (cities) p.region.province else p.region.label.ifBlank { p.city }
            val detail = listOf(area, p.detail).filter { it.isNotBlank() && it != p.name }.joinToString(" · ")
            body.entry(placeIcon(p), p.name, detail, distance(p.point.distanceTo(center))) { choose(p) }
        }
        if (!cities && store.queryProvider == null && query.isNotBlank() && places.isEmpty()) {
            body.add(button("切换搜索服务", Icon.Swap) { switchProvider() })
        }
        body.gap()
    }
    fun lookup(immediate: Boolean = false) {
        val input = query.trim()
        val link = !cities && containsMapLink(input)
        val coordinate = if (link) sharedPlace(input) else parseCoordinate(input)
        val online = provider != null && coordinate == null && !link
        if (online && (onlineStarted || (onlineResults != null && onlineError == null))) return
        val index = ++searchRevision
        val data = network
        val here = searchOrigin
        val center = here ?: map.center
        lastOrigin = here
        lastData = data
        val mapCity = city
        val favorites = store.favorites
        if (online && input.isNotEmpty()) {
            body.removeAllViews()
            body.loadingNote("正在用${provider?.label}搜索…")
        } else if (online) {
            showResults(emptyList(), true)
        }
        body.postDelayed({
            if (index != searchRevision || isDestroyed) return@postDelayed
            onlineStarted = online
            worker.execute {
                if (index != searchRevision) return@execute
                val result = runCatching {
                    val regions = data?.regions
                    when {
                        cities -> rankPlaces(data?.cities.orEmpty().filter { input.removeSuffix("市") in it.name }, center, regions)
                        online && input.isEmpty() -> store.online(provider).nearbyStops(center)
                        online -> {
                            val region = regions?.at(center)?.city.orEmpty().ifBlank { if (here == null) mapCity else "" }
                            store.online(provider).search(input, center, region)
                        }
                        coordinate != null -> listOf(coordinate)
                        link -> error("链接缺少可用坐标，请粘贴完整的地点链接或经纬度。")
                        input == "停车场" -> localParking(assets.open("transit/parking.tsv").bufferedReader(), center)
                            .sortedBy { center.distanceTo(it.point) }.take(20)
                        input.isEmpty() -> data?.search("", center, 8).orEmpty().filter { center.distanceTo(it.point) < 15000 }
                        else -> data?.search(input, center, favorites = favorites)
                            ?: rankPlaces(favorites.filter { it.name.contains(input, true) }, center, regions)
                    }
                }
                runOnUiThread {
                    if (index == searchRevision && !isDestroyed) {
                        onlineStarted = false
                        val places = result.getOrDefault(emptyList())
                        if (online) {
                            onlineResults = places
                            onlineError = result.exceptionOrNull()?.message
                        }
                        showResults(if (online) rankPlaces(places, searchOrigin ?: center, network?.regions, input.isEmpty()) else places,
                            online, result.exceptionOrNull()?.message)
                    }
                }
            }
        }, when {
            immediate -> 0L
            online -> 450L
            input.isEmpty() -> 0L
            else -> 140L
        })
    }
    fun submit() {
        hideKeyboard()
        lookup(immediate = true)
    }
    edit.doAfterTextChanged {
        query = it.toString()
        close.contentDescription = actionLabel()
        onlineStarted = false
        onlineResults = null
        onlineError = null
        lookup()
    }
    edit.setOnEditorActionListener { _, _, _ -> submit(); true }
    refreshSearch = {
        val point = searchOrigin
        val previous = lastOrigin
        val moved = if (point == null || previous == null) point != previous else point.distanceTo(previous) >= 50
        if (!onlineStarted && (moved || network != lastData)) {
            val cached = onlineResults
            if (cached != null && !(moved && query.isBlank())) {
                lastOrigin = point
                lastData = network
                showResults(rankPlaces(cached, point ?: map.center, network?.regions, query.isBlank()), true, onlineError)
            } else {
                onlineResults = null
                lookup()
            }
        }
    }
    lookup()
    if (!cities) edit.post {
        if (edit.isAttachedToWindow) {
            edit.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}

fun MainActivity.placeContent(body: LinearLayout) {
    val place = selected ?: return
    val saved = store.favorites.find { it.point == place.point }
    header(body, saved?.name ?: place.name)
    val region = place.resolvedRegion(network?.regions).label
    if (place.detail.isNotBlank() || region.isNotBlank())
        body.add(label(listOf(region, place.detail).filter { it.isNotBlank() }.joinToString(" · "), 14, secondary))
    body.note("WGS84   " + place.point.coords())
    body.add(row().apply {
        add(button(if (saved != null) "已收藏" else "收藏", Icon.Star, plain = true) {
            editFavorite(place)
        }, 0, WRAP, 1f)
        add(button("分享", Icon.Share, plain = true) {
            val p = place.point
            val link = "https://www.openstreetmap.org/?mlat=${p.lat}&mlon=${p.lon}#map=17/${p.lat}/${p.lon}"
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,
                "${place.name} · ${p.coords()} (WGS84)\n$link")
            startActivity(Intent.createChooser(intent, "分享地点"))
        }, 0, WRAP, 1f)
    })
    body.gap()
    body.add(row().apply {
        add(button("从这里出发") { startPlanning(place, null) }, 0, WRAP, 1f)
        gap()
        add(button("到这里", Icon.Route, true) { startPlanning(null, place) }, 0, WRAP, 1f)
    })
    val cityRoads = app.cityMaps.graph?.contains(place.point) == true
    body.add(row().apply {
        add(button("直线指引", Icon.Compass, plain = true) {
            startPlanning(null, saved ?: place, RouteMode.WALK, WalkSource.DIRECT)
        }, 0, WRAP, 1f)
        if (cityRoads || app.walkingMaps.area != null) {
            gap()
            add(button("离线步行", Icon.Walk, plain = true) {
                startPlanning(null, saved ?: place, RouteMode.WALK, WalkSource.LOCAL)
            }, 0, WRAP, 1f)
        }
    })
    if (cityRoads) body.add(row().apply {
        add(button("离线骑行", Icon.Bike, plain = true) {
            startPlanning(null, saved ?: place, RouteMode.BIKE, WalkSource.LOCAL)
        }, 0, WRAP, 1f)
        gap()
        add(button("离线驾车", Icon.Car, plain = true) {
            startPlanning(null, saved ?: place, RouteMode.DRIVE, WalkSource.LOCAL)
        }, 0, WRAP, 1f)
    })
    val gates = network?.gatesAt(place.point).orEmpty()
    if (gates.isNotEmpty() || place.detail.startsWith("地铁 ·")) {
        body.entry(Icon.Metro, "站内引导", "楼梯、扶梯和出入口通道") { stationGuide.open(place) }
    }
    body.entry(Icon.Car, "停车场与停车位置") { parkingTools(place.point) }
    if (gates.isNotEmpty()) {
        val here = searchOrigin
        body.note("地铁出入口 · 开放情况请以现场为准")
        for (gate in gates.sortedBy { it.point?.let { p -> here?.distanceTo(p) } }) {
            val point = gate.point ?: continue
            val gap = here?.let { "距我 " + distance(it.distanceTo(point)) }.orEmpty()
            body.entry(Icon.Metro, place.name + gate.name, end = gap) {
                select(Place(place.name + gate.name, point, place.city, "地铁出入口"))
            }
        }
    }
}
