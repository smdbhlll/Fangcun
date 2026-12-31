package org.fangcun.map

import android.app.AlertDialog
import android.util.AtomicFile
import android.widget.LinearLayout
import androidx.core.view.doOnNextLayout
import org.json.JSONObject
import java.io.File

internal class StationGuide(private val host: MainActivity) {
    private companion object { val cacheLock = Any() }
    private lateinit var station: Place
    private var walks: StationWalks? = null
    private var pathIndex = 0
    private var index = 0
    private var loading = false
    private var error = ""
    private var revision = 0
    private var preferredGate: Gate? = null
    private var leaving = false
    val path get() = walks?.paths?.getOrNull(pathIndex)
    val step get() = path?.steps?.getOrNull(index)

    fun open(place: Place, gate: Gate? = null, exiting: Boolean = false) = with(host) {
        val point = place.point
        val matched = network?.stations?.filter { it.detail.startsWith("地铁") &&
            (it.point == point || it.name.removeSuffix("站") == place.name.removeSuffix("站") && it.point.distanceTo(point) <= 400) }
            ?.minByOrNull { it.point.distanceTo(point) }
        station = matched ?: place
        preferredGate = gate
        leaving = exiting
        walks = null
        pathIndex = 0
        index = 0
        loading = false
        error = ""
        revision++
        show(Page.STATION)
        map.move(station.point, 17.0)
        load(false)
    }

    private fun load(refresh: Boolean) = with(host) {
        val place = station
        val center = place.point.coords()
        val folder = File(cacheDir, "station-walks")
        val file = AtomicFile(File(folder, "$center.json"))
        val known = network?.gatesAt(place.point).orEmpty()
        if (!refresh && !file.baseFile.exists()) return@with
        val token = ++revision
        loading = true
        error = ""
        render()
        worker.execute {
            val result = runCatching {
                val around = "(around:400,$center)"
                val query = "[out:json][timeout:25];(way[highway~\"^(footway|steps|pedestrian|corridor|path|elevator)$\"]$around;" +
                    "way[indoor=corridor]$around;node[railway=subway_entrance]$around;);out body geom;"
                val bytes = if (refresh) overpass(query) else synchronized(cacheLock) { file.readFully() }
                val data = StationWalks(place, known, JSONObject(bytes.decodeToString()))
                if (refresh) synchronized(cacheLock) {
                    folder.mkdirs()
                    val stream = file.startWrite()
                    try {
                        stream.write(bytes)
                        file.finishWrite(stream)
                    } catch (e: Exception) {
                        file.failWrite(stream)
                        throw e
                    }
                    folder.listFiles()?.filter { it.extension == "json" }?.sortedByDescending { it.lastModified() }
                        ?.drop(12)?.forEach { it.delete() }
                }
                data
            }
            runOnUiThread {
                if (isDestroyed || token != revision || page != Page.STATION) return@runOnUiThread
                loading = false
                result.onSuccess { data ->
                    walks = data
                    val possible = data.paths.indices.filter {
                        val option = data.paths[it]
                        (if (leaving) option.to else option.from) == preferredGate?.name
                    }
                    pathIndex = if (data.paths.size == 1 && preferredGate == null) 0 else possible.singleOrNull() ?: -1
                    index = 0
                }.onFailure {
                    error = if (it is IllegalArgumentException) it.message.orEmpty() else "站内数据读取失败，请联网重试"
                }
                render()
                path?.let { fit(it.journey.legs.single().path) }
            }
        }
    }

    private fun fit(points: List<Point>) = with(host) {
        stage.doOnNextLayout { if (page == Page.STATION) map.fit(points) }
        stage.requestLayout()
    }

    private fun choose(choice: Int, data: StationWalks) = with(host) {
        pathIndex = choice
        index = 0
        render()
        fit(data.paths[choice].journey.legs.single().path)
    }

    fun content(body: LinearLayout) = with(host) {
        header(body, station.name + " · 站内引导")
        val data = walks
        val route = path
        val current = step
        if (loading) body.loadingNote("正在读取站内通道…")
        if (error.isNotEmpty()) body.note(error)
        if (data != null && route != null && current != null) {
            body.entry(Icon.Metro, route.title, "已绘 ${distance(route.meters)}", "切换") {
                val labels = data.paths.map { "${it.title} · ${distance(it.meters)}" }
                AlertDialog.Builder(dialogContext()).setTitle("选择通道方向")
                    .setSingleChoiceItems(labels.toTypedArray(), pathIndex) { dialog, choice ->
                        dialog.dismiss()
                        choose(choice, data)
                    }.setNegativeButton("取消", null).show().styleDialog()
            }
            body.add(col().apply {
                background = shape(mint)
                pad(12, 10)
                add(label("第 ${index + 1} / ${route.steps.size} 段 · 约 ${distance(current.meters)}", 13, secondary))
                gap(4)
                add(label(current.instruction, 19, accent, true))
                val next = route.steps.getOrNull(index + 1)
                gap(4)
                add(label(next?.let { "下一段 · ${it.instruction}" } ?: "到达${route.to}后请核对现场标识", 14, secondary))
                hit { map.fit(current.path) }
            })
            body.gap()
            body.add(row().apply {
                if (index > 0) {
                    add(button("上一段") { index--; render(); fit(route.steps[index].path) }, 0, WRAP, 1f)
                    gap()
                }
                add(button("全览") { map.fit(route.journey.legs.single().path) }, 0, WRAP, 1f)
                gap()
                val last = index == route.steps.lastIndex
                add(button(if (last) "完成" else "下一段", primary = true) {
                    if (last) back() else {
                        index++
                        render()
                        fit(route.steps[index].path)
                    }
                }, 0, WRAP, 1f)
            })
            body.note("绿色为当前段，请对照标识手动切换。通道尽头仅表示已绘路段终点，扶梯方向以现场为准。")
        } else if (data != null && data.paths.isNotEmpty()) {
            val preferred = preferredGate?.name
            val order = data.paths.indices.sortedByDescending {
                (if (leaving) data.paths[it].to else data.paths[it].from) == preferred
            }
            body.note("选择通行方向。通道尽头表示已绘数据的终点，请核对站内标识。")
            for (i in order) {
                val option = data.paths[i]
                val facilities = option.steps.map { it.instruction.substringBefore(" · ") }.distinct()
                body.entry(Icon.Metro, option.title, facilities.joinToString(" · "), distance(option.meters)) {
                    choose(i, data)
                }
            }
        } else if (data != null) {
            body.note("本站缺少与出入口连通的楼梯、扶梯或通道数据。请按站内标识通行。")
        }
        if (!loading) {
            val message = if (data == null) "向 Overpass 发送车站中心，读取周边 400 米内的设施。最近 12 站可离线查看。"
                else "© OpenStreetMap 贡献者 · ${data.date} · 仅显示已绘设施"
            body.entry(Icon.Layers, if (data == null) "下载站内通道" else "更新站内通道", message) { load(true) }
        }
        if (data?.paths.isNullOrEmpty()) for (gate in network?.gatesAt(station.point).orEmpty()) {
            val p = gate.point ?: continue
            body.entry(Icon.Pin, gate.name, end = "地图定位") { map.move(p, 18.5) }
        }
    }
}

internal fun MainActivity.stationEntry(body: LinearLayout, leg: Leg, exiting: Boolean, gate: Gate? = null) {
    if (leg.mode != Mode.METRO) return
    val point = if (exiting) leg.stationPoints.lastOrNull() else leg.stationPoints.firstOrNull()
    val station = Place(if (exiting) leg.to else leg.from, point ?: return)
    body.entry(Icon.Metro, "${station.name} · 站内引导", end = if (exiting) "出站" else "进站") {
        stationGuide.open(station, gate, exiting)
    }
}
