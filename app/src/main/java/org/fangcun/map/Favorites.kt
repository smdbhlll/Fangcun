package org.fangcun.map

import android.app.AlertDialog
import android.graphics.Color
import android.text.InputFilter
import android.widget.LinearLayout
import android.widget.ScrollView

internal val markerIcons = listOf(Icon.Star, Icon.Pin, Icon.Metro, Icon.Car, Icon.Walk, Icon.Bike)
private val colors = listOf(0xffd9840c, 0xff007665, 0xff2871d3, 0xffce4334, 0xff8451bb, 0xff475467).map { it.toInt() }
private val colorNames = listOf("橙色", "青色", "蓝色", "红色", "紫色", "灰色")
private val iconNames = listOf("星标", "地点", "地铁", "停车", "步行", "骑行")

data class Marker(val group: String = "", val icon: Icon = Icon.Star, val color: Int = colors.first())

internal fun MainActivity.editFavorite(place: Place) {
    val saved = store.favorites.find { it.point == place.point }
    val initial = saved ?: place
    val name = fieldView("收藏名称").apply { setText(initial.name); selectAll() }
    val group = fieldView("分类，例如家人、工作、出入口").apply {
        filters = arrayOf(InputFilter.LengthFilter(24))
        setText(initial.marker.group)
    }
    var icon = initial.marker.icon
    var color = initial.marker.color
    val form = col().apply {
        pad(18, 8)
        add(name)
        gap()
        add(group)
        note("图标")
    }
    val icons = row()
    val swatches = row()
    form.add(icons)
    form.note("颜色")
    form.add(swatches)
    fun preview() {
        icons.removeAllViews()
        swatches.removeAllViews()
        markerIcons.forEachIndexed { i, option ->
            icons.add(glyph(option, if (icon == option) Color.WHITE else secondary).apply {
                contentDescription = iconNames[i]
                isSelected = icon == option
                if (isSelected) background = shape(color, 12)
                hit(12) { icon = option; preview() }
            }, 0, dp(42), 1f)
        }
        colors.forEachIndexed { i, tint ->
            swatches.add(glyph(if (color == tint) Icon.Check else Icon.Dot, tint, 25).apply {
                contentDescription = colorNames[i]
                isSelected = color == tint
                if (isSelected) background = shape(soft, 12, tint, 2f)
                hit(12) { color = tint; preview() }
            }, 0, dp(42), 1f)
        }
    }
    preview()
    val dialog = AlertDialog.Builder(dialogContext()).setTitle(if (saved == null) "收藏地点" else "管理收藏")
        .setView(ScrollView(this).apply { addView(form) })
        .setPositiveButton("保存") { _, _ ->
            val updated = initial.copy(name = name.text.toString().trim().ifBlank { initial.name },
                marker = Marker(group.text.toString().trim(), icon, color), isCurrentLocation = false)
            store.saveFavorite(updated)
            if (page == Page.PLACE) selected = updated
            render()
        }.setNegativeButton("取消", null)
    if (saved != null) dialog.setNeutralButton("取消收藏") { _, _ ->
        store.saveFavorite(saved, true)
        render()
    }
    dialog.show().styleDialog(destructiveNeutral = saved != null)
}

internal fun MainActivity.favoriteList(body: LinearLayout) {
    header(body, "收藏")
    val places = store.favorites
    if (places.isEmpty()) return body.note("搜索地点或长按地图，点「收藏」保存常用地点。")
    val groups = places.map { it.marker.group }.distinct().sorted()
    if (favoriteGroup !in groups) favoriteGroup = null
    if (groups.size > 1) {
        val choices = listOf(null) + groups
        val labels = choices.map { it?.ifBlank { "未分类" } ?: "全部分类" }
        val active = choices.indexOf(favoriteGroup)
        body.entry(Icon.Layers, labels[active], end = "筛选") {
            AlertDialog.Builder(dialogContext()).setTitle("收藏分类")
                .setSingleChoiceItems(labels.toTypedArray(), active) { dialog, index ->
                    favoriteGroup = choices[index]
                    dialog.dismiss()
                    render()
                }.show().styleDialog()
        }
    }
    body.note("点按查看位置，长按编辑标记或取消收藏。")
    for (place in places) {
        val marker = place.marker
        if (favoriteGroup != null && marker.group != favoriteGroup) continue
        body.entry(marker.icon, place.name, marker.group.ifBlank { place.detail }, place.city,
            iconColor = marker.color, onLongPress = { editFavorite(place) }) { select(place) }
    }
}
