package org.fangcun.map

import android.app.AlertDialog
import java.io.BufferedReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** The asset is sorted south to north. Scan only on demand, outside the UI thread. */
internal fun localParking(reader: BufferedReader, center: Point): List<Place> = buildList {
    val latitude = (center.lat * 100000).toInt()
    reader.useLines { rows ->
        for (row in rows) {
            val lat = row.substringBefore('\t').toInt()
            if (lat < latitude - 2800) continue
            if (lat > latitude + 2800) break
            val fields = row.split('\t')
            val p = Point(lat / 100000.0, fields[1].toInt() / 100000.0)
            if (abs(p.lon - center.lon) > 0.06 || p.distanceTo(center) > 3000) continue
            add(Place(fields[2].ifBlank { "停车场" }, p, detail = "OSM · 停车场位置估算"))
        }
    }
}

internal fun MainActivity.saveParkedCar(point: Point? = searchOrigin) {
    if (point == null) return toast("请等待定位，或在地图上长按选择停车点")
    val note = fieldView("楼层、车位号（可选）")
    val title = if (store.parked == null) "记录停车位置" else "更新停车位置"
    AlertDialog.Builder(dialogContext()).setTitle(title).setMessage(point.coords()).setView(paddedInput(note))
        .setPositiveButton("保存") { _, _ ->
            val time = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
            val detail = listOf(time, note.text.toString().trim()).filter { it.isNotBlank() }.joinToString(" · ")
            store.saveParking(Place("我的停车位置", point, city, detail))
            render()
            toast("已保存停车位置")
        }.setNegativeButton("取消", null).show().styleDialog()
}

internal fun MainActivity.parkingTools(point: Point? = null) {
    val saved = store.parked
    val menu = linkedMapOf<String, () -> Unit>()
    val center = point ?: searchOrigin ?: map.center
    val area = when {
        point != null -> "此处"
        searchOrigin != null -> "我"
        else -> "地图中心"
    }
    menu["查找${area}附近停车场"] = { findParking(center) }
    if (saved != null) {
        if (app.ride == null) menu["步行寻车"] = { startPlanning(null, saved, RouteMode.WALK) }
        menu["查看停车位置"] = { select(saved) }
        menu["清除停车位置"] = {
            store.saveParking(null)
            if (page == Page.PLACE && selected == saved) back() else render()
            toast("已清除停车位置")
        }
    }
    if (point != null) menu["将此处记为停车位置"] = { saveParkedCar(point) }
    menu["记录当前停车位置"] = { saveParkedCar() }
    AlertDialog.Builder(dialogContext()).setTitle(saved?.detail ?: "停车与寻车")
        .setItems(menu.keys.toTypedArray()) { _, index -> menu.values.elementAt(index)() }
        .setNegativeButton("取消", null).show().styleDialog()
}

internal fun MainActivity.findParking(center: Point, asDestination: Boolean = false) {
    val provider = store.queryProvider?.takeUnless {
        asDestination && roadSource == WalkSource.LOCAL || app.ride?.journey?.walkSource == WalkSource.LOCAL
    }
    val progress = AlertDialog.Builder(dialogContext()).setMessage("正在查找附近停车场…")
        .setNegativeButton("取消", null).show().styleDialog()
    worker.execute {
        val results = runCatching {
            val online = provider?.let { p -> runCatching { store.online(p).parking(center) }.getOrNull() }.orEmpty()
                .filter { center.distanceTo(it.point) <= 3000 }
            val places = online.ifEmpty { localParking(assets.open("transit/parking.tsv").bufferedReader(), center) }
            val source = if (online.isEmpty()) "离线估算" else provider?.label
            source to places.distinctBy { it.point }.sortedBy { center.distanceTo(it.point) }.take(12)
        }
        runOnUiThread {
            if (isDestroyed || isFinishing || !progress.isShowing) return@runOnUiThread
            progress.dismiss()
            val (source, places) = results.getOrElse { return@runOnUiThread toast("停车场查询失败，请稍后重试") }
            if (places.isEmpty()) return@runOnUiThread toast("3 公里内未找到停车场")
            val labels = places.map { it.name + " · " + center.directionTo(it.point) + " " + distance(center.distanceTo(it.point)) +
                if (it.detail.isNotBlank() && provider != null && source != "离线估算") "\n" + it.detail else "" }
            AlertDialog.Builder(dialogContext()).setTitle("附近停车场 · $source")
                .setItems(labels.toTypedArray()) { _, index ->
                    val place = places[index]
                    if (asDestination) {
                        destination = place
                        calculate()
                    } else select(place)
                }.setNegativeButton("取消", null).show().styleDialog()
        }
    }
}
