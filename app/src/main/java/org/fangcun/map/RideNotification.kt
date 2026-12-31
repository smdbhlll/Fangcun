package org.fangcun.map

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/** One ongoing notification for the active trip. Repost it using the same service ID. */
class RideNotification(private val context: Context) {
    companion object {
        const val OPEN = "org.fangcun.map.OPEN_RIDE"
        const val ARRIVAL = 74
        private const val CHANNEL = "ride_progress"
        private const val STOP_ACTION = "miui.focus.action_stop"
        private const val RIDE_ICON = "miui.focus.pic_ride"
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }

    private val open = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).setAction(OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), FLAGS)
    private val stop = PendingIntent.getService(context, 0,
        Intent(context, RideService::class.java).setAction(RideService.STOP), FLAGS)

    init {
        val channel = NotificationChannel(CHANNEL, "驾车、骑行、步行与乘车导航", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun build(line: String, station: String, remaining: Int, total: Int, destination: String,
              status: String, reminder: String): Notification {
        val count = total.coerceAtLeast(1)
        val left = remaining.coerceIn(0, count)
        val waiting = status == "等待定位"
        val stale = status.startsWith("上次")
        val progress = when {
            waiting -> "共 $count 站"
            stale -> "上次确认还剩 $left 站"
            left == 0 -> "已到站"
            else -> "还剩 $left 站"
        }
        val chip = when {
            waiting -> "定位中"
            stale -> "待更新"
            left == 0 -> "已到站"
            else -> "剩${left}站"
        }
        val title = "$line · $progress"
        val detail = when {
            reminder.isNotEmpty() -> reminder
            waiting -> "$status · $station 上车 → $destination 下车"
            left == 0 -> "$station 到站，请下车"
            else -> "$status $station · $destination 下车"
        }
        val notification = builder(title, detail, chip)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setProgress(count, count - left, waiting)
            .build()
        // The OS enforces app and scene eligibility. Keep standard Android content usable everywhere.
        notification.extras.putAll(island(station, line, destination, status, progress, chip))
        return notification
    }

    fun arrival(message: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel("arrival", "目的地范围提醒", NotificationManager.IMPORTANCE_HIGH)
        channel.enableVibration(true)
        manager.createNotificationChannel(channel)
        val notice = NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_ride).setContentTitle("目的地提醒").setContentText(message)
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(60000).build()
        try { manager.notify(ARRIVAL, notice) } catch (_: SecurityException) { /* In-app notice still works. */ }
    }

    fun roadState(road: RoadTracker): Notification {
        val state = road.state
        val remaining = distance(state.remaining)
        val chip = when (state.phase) {
            RoadPhase.WAITING -> "定位中"
            RoadPhase.ARRIVED -> "已到达"
            RoadPhase.OFF_ROUTE -> "已偏航"
            RoadPhase.MOVING -> remaining.replace(" ", "")
        }
        val detail = if (state.phase == RoadPhase.MOVING) "${road.target} · 剩余$remaining" else state.instruction
        val title = if (road.mode.vehicle) road.mode.label + " · " + state.prompt else state.prompt
        val lane = state.lanePrompt?.let { prompt ->
            if (state.followingAdvice.isEmpty()) prompt else "$prompt\n${state.followingAdvice}"
        }
        return builder(title, lane ?: detail, chip)
            .setStyle(NotificationCompat.BigTextStyle().bigText(lane ?: detail))
            .setProgress(road.length, (road.length - state.remaining).coerceAtLeast(0), state.phase == RoadPhase.WAITING)
            .build()
    }

    private fun builder(title: String, detail: String, chip: String) = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_ride)
            .setColor(0xFF007665.toInt())
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentTitle(title)
            .setContentText(detail)
            .setShortCriticalText(chip)
            .setRequestPromotedOngoing(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(R.drawable.ic_ride, "结束导航", stop)

    // Xiaomi's documented client protocol, expanded template 10 and two-part summary template 2.
    // https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131
    private fun island(station: String, line: String, destination: String, status: String,
                       progress: String, chip: String): Bundle {
        val icon = Icon.createWithResource(context, R.drawable.ic_ride)
        val stopAction = Notification.Action.Builder(icon, "结束提醒", stop).build()
        val pic = JSONObject().put("type", 1).put("pic", RIDE_ICON)
        val compact = when {
            status == "等待定位" -> "待上车"
            station.length > 5 -> station.take(4) + "…"
            else -> station
        }
        val left = JSONObject().put("type", 1).put("picInfo", pic)
            .put("textInfo", JSONObject().put("title", compact))
        val big = JSONObject().put("imageTextInfoLeft", left)
            .put("textInfo", JSONObject().put("title", chip))
        val summary = JSONObject().put("islandProperty", 1)
            .put("bigIslandArea", big).put("smallIslandArea", JSONObject().put("picInfo", pic))
        val base = JSONObject().put("type", 2)
            .put("title", "$status $station".take(48))
            .put("content", "$line · ${destination}下车".take(60))
        val hint = JSONObject().put("type", 1).put("title", progress)
            .put("actionInfo", JSONObject().put("action", STOP_ACTION).put("clickWithCollapse", true))
        val params = JSONObject().put("protocol", 1).put("business", "navigation")
            .put("updatable", true).put("filterWhenNoPermission", false)
            .put("islandFirstFloat", false).put("enableFloat", false)
            .put("ticker", chip).put("aodTitle", chip)
            .put("param_island", summary).put("baseInfo", base)
            .put("picInfo", JSONObject().put("type", 1)).put("hintInfo", hint)
        return Bundle().apply {
            putString("miui.focus.param", JSONObject().put("param_v2", params).toString())
            putBundle("miui.focus.pics", Bundle().apply { putParcelable(RIDE_ICON, icon) })
            putBundle("miui.focus.actions", Bundle().apply { putParcelable(STOP_ACTION, stopAction) })
        }
    }
}
