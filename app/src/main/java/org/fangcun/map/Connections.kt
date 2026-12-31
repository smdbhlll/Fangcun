package org.fangcun.map

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup

private val advances = listOf("到站", "提前一站", "提前两站及一站")
private val radii = listOf(0, 150, 300, 500, 800)

internal fun MainActivity.alertSummary(): String {
    val radius = prefs.getInt("alertRadius", 0)
    return advances[prefs.getInt("advanceStops", 2)] + if (radius > 0) " · $radius 米" else ""
}

internal fun MainActivity.rideAlerts() {
    val context = dialogContext()
    val form = col().apply { pad(18, 6) }
    val tint = ColorStateList.valueOf(accent)
    fun choices(labels: List<String>, selected: Int): RadioGroup {
        val group = RadioGroup(context)
        labels.forEach { value ->
            group.addView(RadioButton(context).apply {
                text = value
                setTextColor(ink)
                buttonTintList = tint
            })
        }
        group.check(group.getChildAt(selected).id)
        form.add(group)
        return group
    }
    val advance = choices(advances, prefs.getInt("advanceStops", 2))
    form.note("定位准确时，按距下车站的直线距离追加提醒")
    val radius = choices(radii.map { if (it == 0) "关闭距离提醒" else "$it 米" }, radii.indexOf(prefs.getInt("alertRadius", 0)))
    val vibration = CheckBox(context).apply {
        text = "提醒时震动"
        setTextColor(ink)
        buttonTintList = tint
        isChecked = prefs.getBoolean("rideVibrate", true)
    }
    form.add(vibration)
    AlertDialog.Builder(context).setTitle("下车提醒")
        .setView(android.widget.ScrollView(context).apply { addView(form) })
        .setPositiveButton("保存") { _, _ ->
            prefs.edit().putInt("advanceStops", advance.indexOfChild(advance.findViewById(advance.checkedRadioButtonId)))
                .putInt("alertRadius", radii[radius.indexOfChild(radius.findViewById(radius.checkedRadioButtonId))])
                .putBoolean("rideVibrate", vibration.isChecked).apply()
            render()
        }.setNegativeButton("取消", null).show().styleDialog()
}

internal val Leg.walkStart get() = exit?.point ?: path.first()
internal val Leg.walkEnd get() = entrance?.point ?: path.last()

internal fun Journey.withWalk(index: Int, street: Leg): Journey {
    val local = street.accessStart != null
    val old = legs[index]
    require(old.straightLine && street.mode == Mode.WALK && street.path.size >= 2)
    // A local route already includes the gaps between its projected points and the entrances.
    val start = street.accessStart ?: street.path.first()
    val end = street.accessEnd ?: street.path.last()
    val gap = old.path.first().distanceTo(start) + old.path.last().distanceTo(end)
    val improved = street.copy(from = old.from, to = old.to, title = old.title, entrance = old.entrance, exit = old.exit,
        meters = street.meters + gap, minutes = street.minutes + (gap + 74) / 75,
        instructions = listOfNotNull(old.exit?.let { "从${it.name}出站" }) + street.instructions +
            listOfNotNull(old.entrance?.let { "从${it.name}进站" }))
    val delta = improved.minutes - old.minutes
    val sourceName = when {
        local && "OSRM" in source || !local && "离线路网" in source -> "离线路网和 OSRM"
        local -> "离线路网"
        else -> "OSRM"
    }
    return copy(legs = legs.toMutableList().apply { set(index, improved) }, minutes = minutes + delta,
        durationSeconds = durationSeconds + delta * 60, source = "离线换乘 · $sourceName 步行",
        note = "道路接驳由 $sourceName 提供，未规划路段和站内距离按直线估算。出入口请以现场为准。")
}

internal fun MainActivity.refineWalk(plan: Journey, index: Int, local: Boolean = false) {
    if (resolvingWalk != null) return toast("请等待当前步行查询完成")
    val walk = plan.legs[index]
    val roads = if (local) app.offlineRoads(RouteMode.WALK) else null
    resolvingWalk = walk
    render()
    worker.execute {
        val result = runCatching {
            val start = Place(walk.from, walk.walkStart)
            val end = Place(walk.to, walk.walkEnd)
            val street = if (roads != null) {
                roads.route(start, end, RouteMode.WALK, RoutePreference.SHORT, prefs.getBoolean("avoidSteps", false))
            } else Osrm.routes(start, end, RouteMode.WALK).first()
            plan.withWalk(index, street.legs.single())
        }
        runOnUiThread {
            if (isDestroyed || resolvingWalk !== walk) return@runOnUiThread
            resolvingWalk = null
            if (journey !== plan || app.ride != null) return@runOnUiThread
            result.onSuccess { updated ->
                plans = plans.toMutableList().apply { set(chosen, updated) }
                map.fit(updated.legs[index].path)
            }.onFailure {
                toast(when {
                    it is Osrm.Cooldown -> "请在${(it.delayMillis + 999) / 1000}秒后重试"
                    local -> it.message ?: "离线步行规划失败"
                    else -> "查询失败，保留直线估算"
                })
            }
            render()
        }
    }
}
