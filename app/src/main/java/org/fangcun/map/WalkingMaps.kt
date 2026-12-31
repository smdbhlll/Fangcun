package org.fangcun.map

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.widget.LinearLayout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

internal fun overpass(query: String): ByteArray {
    val url = "https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(query, "UTF-8")
    val request = URL(url).openConnection() as HttpsURLConnection
    return try {
        request.connectTimeout = 10000
        request.readTimeout = 35000
        request.setRequestProperty("User-Agent", "Fangcun/1.4.1 (Android; https://github.com/smdbhlll/Fangcun)")
        require(request.responseCode == 200) { "路网服务暂时不可用，请稍后重试" }
        request.inputStream.use { input ->
            val buffer = ByteArray(16384)
            val bytes = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(bytes.size() + count <= 5 * 1024 * 1024) { "该区域数据超过 5 MB，请缩小范围" }
                bytes.write(buffer, 0, count)
            }
            bytes.toByteArray()
        }
    } finally {
        request.disconnect()
    }
}

/** One user-selected area independent of the tile cache. Only publish complete replacements. */
internal class WalkingMaps(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "walking.osm"))
    private val main = Handler(Looper.getMainLooper())
    var changed: (() -> Unit)? = null
    var area: WalkArea? = null
        private set
    var busy = false
        private set
    var error: String? = null
        private set

    init {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) runTask {
            DataInputStream(file.openRead().buffered()).use { input ->
                val center = Point(input.readDouble(), input.readDouble())
                WalkArea(center, input.readInt(), JSONObject(input.readBytes().decodeToString()))
            }
        }
    }

    private fun runTask(operation: () -> WalkArea?) {
        if (busy) return
        busy = true
        error = null
        changed?.invoke()
        thread(name = "Fangcun-walk-map") {
            val result = runCatching(operation)
            main.post {
                busy = false
                result.onSuccess { area = it }.onFailure {
                    error = if (it is IllegalArgumentException) it.message else "未能读取步行路网，请检查网络或稍后重试"
                }
                changed?.invoke()
            }
        }
    }

    fun delete() = runTask {
        file.delete()
        check(!file.baseFile.exists())
        null
    }

    fun download(center: Point, radius: Int) = runTask {
        val query = "[out:json][timeout:25];way[highway](around:$radius,${center.coords()});out body geom;"
        val data = overpass(query)
        val parsed = WalkArea(center, radius, JSONObject(data.decodeToString()))
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream)
            output.writeDouble(center.lat)
            output.writeDouble(center.lon)
            output.writeInt(radius)
            output.write(data)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        parsed
    }
}

internal fun MainActivity.offlineEntry(body: LinearLayout) {
    val maps = app.walkingMaps
    val area = maps.area
    val status = when {
        maps.busy -> "正在读取路网…"
        area != null -> "半径 ${distance(area.radius)} · ${area.date}"
        else -> "下载地图中心附近的道路，断网也能规划步行"
    }
    body.entry(Icon.Walk, "离线步行路网", status, if (area == null) "下载" else "更新") {
        if (maps.busy) return@entry
        val center = map.center
        val sizes = listOf(500, 1000, 2000)
        var index = 1
        val message = "中心 ${center.coords()}\n将中心和半径发送给 Overpass，下载 OSM 道路。仅保留一个区域，下载成功后替换旧包。"
        AlertDialog.Builder(dialogContext()).setTitle("下载步行路网")
            .setSingleChoiceItems(sizes.map { distance(it) }.toTypedArray(), index) { _, choice -> index = choice }
            .setView(paddedInput(label(message, 13, secondary)))
            .setPositiveButton("下载") { _, _ -> maps.download(center, sizes[index]) }
            .setNegativeButton("取消", null).show().styleDialog()
    }
    maps.error?.let { body.note(it) }
    if (area == null) return
    body.add(row().apply {
        add(button("查看离线区域", Icon.Layers) {
            store.provider = null
            prefs.edit().putBoolean("tiles", false).apply()
            styleMap()
            show(Page.HOME)
            position.pan()
            map.move(area.center, if (area.radius == 500) 15.5 else if (area.radius == 1000) 14.5 else 13.5)
        }, 0, WRAP, 1f)
        gap()
        add(button("删除", danger = true) {
            if (!maps.busy) AlertDialog.Builder(dialogContext()).setTitle("删除离线步行路网？")
                .setPositiveButton("删除") { _, _ -> maps.delete() }
                .setNegativeButton("取消", null).show().styleDialog()
        }, WRAP)
    })
}
