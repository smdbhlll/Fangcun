package org.fangcun.map

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

private const val SNAPSHOT = "2026-12-30"
private fun mb(bytes: Long) = String.format(Locale.ROOT, "%.1f MB", bytes / 1e6)

internal class CityPack(fields: List<String>) {
    val id = fields[0]
    val name = fields[1]
    val center = Point(fields[2].toDouble(), fields[3].toDouble())
    val size = fields[4].toLong()
    val downloadSize = fields[5].toLong()
    val digest = fields[6]
    val filename = "roads-$id.fcm.gz"
}

/** Only the catalog shipped in the APK can authorize a new road graph. File replacement
 * uses rename so navigation can keep reading the previous mapping until the trip ends. */
internal class CityMaps(private val context: Context) {
    val packs = context.assets.open("cities.tsv").bufferedReader().useLines { lines ->
        lines.map { CityPack(it.split('\t')) }.toList()
    }
    private val directory = File(context.filesDir, "roads")
    private val prefs = context.getSharedPreferences("roads", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val staging = File(directory, "pending")
    private fun file(pack: CityPack) = File(directory, pack.digest)
    fun installed(pack: CityPack) = file(pack).length() == pack.size
    var graph: CityGraph? = null
        private set
    var changed: (() -> Unit)? = null
    var status: String? = null
        private set
    val busy get() = status != null
    var error: String? = null
        private set
    @Volatile private var cancelled = false
    @Volatile var progress = ""
        private set

    init {
        staging.delete()
        packs.find { it.id == prefs.getString("selected", null) && installed(it) }?.let { select(it) }
    }

    private fun task(message: String, operation: () -> CityGraph?) {
        if (busy) return
        cancelled = false
        error = null
        progress = ""
        status = message
        changed?.invoke()
        thread(name = "Fangcun-city") {
            val result = runCatching(operation)
            staging.delete()
            main.post {
                status = null
                result.onSuccess { map ->
                    graph = map
                    prefs.edit().putString("selected", packs.find { it.name == map?.name }?.id).apply()
                }.onFailure {
                    error = when (it) {
                        is CancellationException -> null
                        is IllegalArgumentException -> it.message
                        else -> "未能读取城市包，请检查网络、文件和可用空间后重试"
                    }
                }
                changed?.invoke()
            }
        }
    }

    private fun open(pack: CityPack, path: File) = path.inputStream().channel.use { channel ->
        require(channel.size() == pack.size) { "城市包不完整，请重新下载" }
        CityGraph(pack.name, channel.map(FileChannel.MapMode.READ_ONLY, 0, pack.size))
    }

    fun select(pack: CityPack) = task("正在打开") { open(pack, file(pack)) }

    fun delete(pack: CityPack) = task("正在删除") {
        require(file(pack).delete()) { "删除失败，请重试" }
        graph?.takeUnless { it.name == pack.name }
    }

    fun cancel() { cancelled = true }

    fun download(pack: CityPack) = task("正在下载") {
        val url = "https://github.com/smdbhlll/Fangcun/releases/download/maps-$SNAPSHOT/${pack.filename}"
        val request = URL(url).openConnection() as HttpsURLConnection
        try {
            request.connectTimeout = 15000
            request.readTimeout = 30000
            request.setRequestProperty("Accept-Encoding", "identity")
            require(request.responseCode == 200) { "无法下载，请稍后重试或从文件导入" }
            request.inputStream.use { install(it, pack) }
        } finally {
            request.disconnect()
        }
    }

    fun importFile(uri: Uri) = task("正在导入") {
        require(uri.scheme == "content") { "请从系统文件选择器导入" }
        requireNotNull(context.contentResolver.openInputStream(uri)).use { install(it, null) }
    }

    private fun install(source: InputStream, expected: CityPack?): CityGraph {
        directory.mkdirs()
        val limit = expected?.size ?: packs.maxOf { it.size }
        val hash = MessageDigest.getInstance("SHA-256")
        var total = 0L
        GZIPInputStream(source.buffered(65536), 65536).use { input ->
            staging.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    if (cancelled) throw CancellationException()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= limit) { "文件超过城市包大小限制" }
                    hash.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    progress = if (expected == null) mb(total) else "${total * 100 / limit}%"
                }
                output.fd.sync()
            }
        }
        val digest = hash.digest().joinToString("") { "%02x".format(it) }
        val pack = requireNotNull(packs.find { it.digest == digest && it.size == total && (expected == null || it == expected) }) {
            "城市包校验失败，请使用 $SNAPSHOT 版地图文件"
        }
        val map = open(pack, staging)
        if (cancelled) throw CancellationException()
        check(staging.renameTo(file(pack)))
        return map
    }
}

internal fun MainActivity.cityEntry(body: LinearLayout) {
    val maps = app.cityMaps
    val current = maps.graph
    val detail = current?.let { "${it.name} · $SNAPSHOT" } ?: "驾车、骑行和步行 · ${maps.packs.size} 城"
    body.entry(Icon.Layers, "城市离线地图", maps.status ?: detail, if (maps.busy) "进度" else "管理") {
        if (maps.busy) {
            val status = maps.status
            val dialog = AlertDialog.Builder(dialogContext()).setTitle("城市离线地图")
                .setMessage(status).setNegativeButton("关闭", null)
                .setNeutralButton("取消下载") { _, _ -> maps.cancel() }.show().styleDialog()
            fun update() {
                if (!dialog.isShowing) return
                if (!maps.busy) return dialog.dismiss()
                dialog.setMessage("$status ${maps.progress}")
                body.postDelayed({ update() }, 500)
            }
            update()
            return@entry
        }
        val downloaded = maps.packs.filterTo(mutableSetOf(), maps::installed)
        val packs = maps.packs.sortedBy { when {
            it.name == city -> 0
            it in downloaded -> 1
            else -> 2
        } }
        val options = packs.map { pack ->
            val state = when {
                pack.name == current?.name -> "使用中"
                pack in downloaded -> "已下载"
                else -> mb(pack.downloadSize)
            }
            "${pack.name}   ·   $state"
        }
        AlertDialog.Builder(dialogContext()).setTitle("城市离线地图")
            .setItems(options.toTypedArray()) { _, which -> managePack(packs[which]) }
            .setNeutralButton("导入文件") { _, _ -> pickCityFile.launch(arrayOf("*/*")) }
            .setNegativeButton("关闭", null).show().styleDialog()
    }
    maps.error?.let { body.note(it) }
    if (current != null && page == Page.STYLE) {
        body.add(button("查看${current.name}离线地图", Icon.Layers) {
            prefs.edit().putBoolean("tiles", false).apply()
            styleMap()
            show(Page.HOME)
            position.pan()
            map.move(maps.packs.first { it.name == current.name }.center, 14.0)
        })
    }
}

private fun MainActivity.managePack(pack: CityPack) {
    val maps = app.cityMaps
    val dialog = AlertDialog.Builder(dialogContext()).setTitle("${pack.name}离线地图")
        .setNegativeButton("取消", null)
    if (maps.installed(pack)) {
        dialog.setMessage("$SNAPSHOT · ${mb(pack.size)} · © OpenStreetMap 贡献者")
            .setPositiveButton("使用") { _, _ -> maps.select(pack) }
            .setNeutralButton("删除") { _, _ ->
                AlertDialog.Builder(dialogContext()).setTitle("删除${pack.name}离线地图？")
                    .setPositiveButton("删除") { _, _ -> maps.delete(pack) }
                    .setNegativeButton("取消", null).show().styleDialog()
            }
    } else {
        dialog.setMessage("从 GitHub 下载 ${mb(pack.downloadSize)}，占用 ${mb(pack.size)}。完成后自动选用此城市。\n\n道路来自 © OpenStreetMap 贡献者（$SNAPSHOT），覆盖取决于当地数据。也可导入 ${pack.filename}。")
            .setPositiveButton("下载") { _, _ -> maps.download(pack) }
    }
    dialog.show().styleDialog()
}
