package org.fangcun.map

import android.app.AlertDialog
import android.widget.LinearLayout
import org.json.JSONObject

/** Route samples are sent only after the user asks to load lane coverage. */
internal class DriveLanes(private val host: MainActivity) {
    private var requested: Journey? = null
    private var loaded: Journey? = null
    private var atlas: LaneAtlas? = null
    private var samples = emptyList<LaneGuide>()

    fun atlasFor(plan: Journey) = if (plan === loaded) atlas else host.app.walkingMaps.area?.carLanes
    fun loading(plan: Journey) = requested === plan
    fun request(plan: Journey) = load(plan)

    fun entry(body: LinearLayout, plan: Journey) = with(host) {
        val leg = plan.legs.single()
        if (!plan.driving || leg.path.size < 2) return@with
        val previews = leg.laneGuides + if (plan === loaded) samples else emptyList()
        if (previews.isNotEmpty()) {
            body.entry(Icon.Route, "三维车道预览", "${previews.size} 处 · 按行车方向从左编号") {
                preview(leg, previews.sortedBy { it.index })
            }
        }
        if (requested === plan) {
            body.loadingNote("正在匹配沿途车道…")
        } else if (loaded === plan) {
            body.note("已载入 ${samples.size} 处车道断面。蓝车表示估算位置，车道线附近或精度不足时隐藏。")
        } else {
            val action = if (plan.walkSource == WalkSource.LOCAL) "联网加载车道级导航" else "加载车道级导航"
            body.entry(Icon.Car, action, "显示建议车道并估算所在车道 · 实验功能") {
                AlertDialog.Builder(dialogContext()).setTitle("加载沿途车道")
                    .setMessage("向 Overpass 发送前段路线采样点，最多 10 公里。仅本次路线使用。单向道路上，连续高精度定位可估算车道。地图可能存在偏移，请以实际标线为准。")
                    .setPositiveButton("加载") { _, _ -> load(plan) }.setNegativeButton("取消", null).show().styleDialog()
            }
        }
    }

    private fun load(plan: Journey) = with(host) {
        if (requested === plan) return@with
        val path = plan.legs.single().path
        requested = plan
        render()
        worker.execute {
            val result = runCatching {
                val points = mutableListOf(path.first())
                var length = 0
                var end = 0
                for (i in 1..path.lastIndex) {
                    length += path[i - 1].distanceTo(path[i])
                    if (length > 10000 || points.size >= 160) break
                    end = i
                    if (points.last().distanceTo(path[i]) >= 55 || i == path.lastIndex) points.add(path[i])
                }
                require(points.size >= 2) { "沿途采样点不足" }
                val coords = points.joinToString(",") { it.coords() }
                val query = "[out:json][timeout:25];way[highway][lanes](around:35,$coords);out body geom;"
                val data = JSONObject(overpass(query).decodeToString())
                require(!data.has("remark")) { "车道数据不完整，请稍后重试" }
                val roads = LaneAtlas(data)
                val sections = mutableListOf<LaneGuide>()
                val visited = mutableSetOf<Long>()
                for (i in 0 until end) {
                    val a = path[i]
                    val b = path[i + 1]
                    if (a.distanceTo(b) < 3) continue
                    val mid = Point((a.lat + b.lat) / 2, (a.lon + b.lon) / 2)
                    val road = roads.match(mid, a.bearingTo(b), mid)?.road ?: continue
                    if (visited.add(road.id)) sections.add(road.layout.copy(index = i))
                }
                require(sections.isNotEmpty()) { "该路段缺少可匹配的单向多车道数据" }
                roads to sections
            }
            runOnUiThread {
                if (isDestroyed || requested !== plan) return@runOnUiThread
                requested = null
                result.onSuccess { (roads, sections) ->
                    atlas = roads
                    samples = sections
                    loaded = plan
                    val active = app.ride?.takeIf { it.journey === plan }
                    active?.laneAtlas = roads
                    if (active != null) app.changed?.invoke()
                }.onFailure {
                    if (journey === plan) toast(if (it is IllegalArgumentException) it.message.orEmpty() else "车道下载失败，请稍后重试")
                }
                if (page == Page.PLAN || page == Page.DETAILS) render()
            }
        }
    }

    private fun preview(leg: Leg, guides: List<LaneGuide>) = with(host) {
        var index = 0
        val layout = col().apply { pad(16, 8) }
        fun showGuide() {
            layout.removeAllViews()
            val guide = guides[index]
            val suggested = guide.lanes.any { it.recommended }
            val segment = (if (suggested) guide.index - 1 else guide.index).coerceIn(0, leg.path.lastIndex - 1)
            val road = leg.steps.lastOrNull { it.start <= segment }?.road.orEmpty().ifBlank { "沿途道路" }
            layout.add(label("$road · ${guide.lanes.size} 车道", 17, ink, true))
            layout.gap()
            layout.add(LaneView(host, guide, leg.path).apply { preview(segment) }, MATCH, dp(165))
            layout.note(if (suggested) "绿色建议走${guide.recommendation}" else "道路断面示意 · 箭头以已绘标线为准")
            layout.add(row().apply {
                if (index > 0) add(button("上一处") { index--; showGuide() }, 0, WRAP, 1f)
                add(label("${index + 1} / ${guides.size}").apply { gravity = android.view.Gravity.CENTER }, 0, WRAP, 1f)
                if (index < guides.lastIndex) add(button("下一处") { index++; showGuide() }, 0, WRAP, 1f)
            })
        }
        showGuide()
        AlertDialog.Builder(dialogContext()).setTitle("三维车道预览").setView(layout)
            .setPositiveButton("关闭", null).show().styleDialog()
    }
}
