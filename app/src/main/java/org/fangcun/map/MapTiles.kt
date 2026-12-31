package org.fangcun.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal data class Tile(val z: Int, val x: Int, val y: Int, val terrain: Boolean = false) {
    fun parent(levels: Int) = Tile(z - levels, x shr levels, y shr levels, terrain)
}

/** Keep the map cache private: Android's global HTTP cache would also cache API queries. */
internal class MapTiles(context: Context, private val refresh: (Long) -> Unit) {
    private val userAgent = "Fangcun/1.3.0 (Android; " + context.packageName + "; https://github.com/smdbhlll/Fangcun)"
    private val reader = Executors.newSingleThreadExecutor()
    private val downloads = Executors.newFixedThreadPool(3)
    private val downloading = ConcurrentHashMap.newKeySet<Tile>()
    private data class Image(val bitmap: Bitmap, val expires: Long)
    private val memory = object : LruCache<Tile, Image>(12 * 1024 * 1024) {
        override fun sizeOf(key: Tile, value: Image) = value.bitmap.allocationByteCount
    }
    private val disk = TileDirectory(File(context.cacheDir, "osm"))
    @Volatile private var wanted: Set<Tile> = emptySet()
    @Volatile private var retryAt = 0L
    @Volatile private var generation = 0
    @Volatile private var closed = false

    val bytes get() = disk.bytes

    fun setLimit(mb: Int) {
        val limit = mb.coerceAtLeast(0) * 1024L * 1024
        if (closed || disk.limit == limit) return
        disk.limit = limit
        reader.execute { disk.resize() }
    }

    operator fun get(key: Tile): Bitmap? = memory.get(key)?.bitmap

    /** Only request tiles that intersect the settled viewport, starting in the middle. */
    fun show(view: Set<Tile>) {
        if (closed || wanted == view) return
        wanted = view
        val version = generation
        if (view.isEmpty()) return
        // A slow request for one missing tile must never block cached neighbours.
        reader.execute {
            for (key in view) {
                if (closed || wanted !== view) break
                if (key in downloading || (memory.get(key)?.expires ?: 0) > System.currentTimeMillis()) continue
                load(key, version)
            }
        }
    }

    private fun load(key: Tile, version: Int) {
        val cached = disk.read(key)
        val oldImage = memory.get(key)?.bitmap ?: cached?.decode()
        if (oldImage != null && cached != null) {
            memory.put(key, Image(oldImage, cached.expires))
            refresh(0)
            if (cached.expires > System.currentTimeMillis()) return
        }
        if (oldImage == null) preview(key)
        if (closed || key !in wanted || SystemClock.elapsedRealtime() < retryAt) return
        downloading.add(key)
        downloads.execute {
            try {
                if (!closed && key in wanted && SystemClock.elapsedRealtime() >= retryAt) {
                    update(key, version, cached?.takeIf { oldImage != null }, oldImage)
                }
            } finally {
                downloading.remove(key)
            }
        }
    }

    // A previous visit may have used a coarser level. Only look on the device.
    private fun preview(key: Tile) {
        for (level in 1..2) {
            val parent = key.parent(level)
            if (memory.get(parent) != null || memory.size() >= memory.maxSize()) return
            val entry = disk.read(parent) ?: continue
            val image = entry.decode() ?: continue
            memory.put(parent, Image(image, entry.expires))
            refresh(0)
            return
        }
    }

    private fun update(key: Tile, version: Int, cached: TileEntry?, oldImage: Bitmap?) {
        try {
            val tile = fetch(key, cached) ?: return
            val image = if (tile.data === cached?.data) oldImage else tile.decode()
            if (image == null || closed) return
            memory.put(key, Image(image, tile.expires))
            refresh(0)
            // A clear during download must not re-populate the disk or blank the map.
            if (tile.expires > 0) disk.write(key, tile) { version == generation }
        } catch (_: IOException) {
            backOff(12_000)
        }
    }

    private fun backOff(delay: Long) {
        retryAt = maxOf(retryAt, SystemClock.elapsedRealtime() + delay)
        if (!closed) refresh((retryAt - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 100)
    }

    fun retry() {
        if (SystemClock.elapsedRealtime() >= retryAt) wanted = emptySet()
    }

    private fun fetch(key: Tile, cached: TileEntry?): TileEntry? {
        val server = if (key.terrain) "a.tile.opentopomap.org" else "tile.openstreetmap.org"
        val url = URL("https://$server/${key.z}/${key.x}/${key.y}.png")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 7000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", userAgent)
            if (cached != null) {
                if (cached.etag.isNotEmpty()) connection.setRequestProperty("If-None-Match", cached.etag)
                if (cached.modified > 0) connection.ifModifiedSince = cached.modified
            }
            val data = when (connection.responseCode) {
                200 -> connection.inputStream.use { it.readBytes() }
                304 -> cached?.data ?: return null
                403, 429, 503 -> {
                    val retry = connection.getHeaderFieldInt("Retry-After", 600).coerceAtLeast(60)
                    backOff(retry * 1000L)
                    return null
                }
                else -> return null
            }
            val control = connection.getHeaderField("Cache-Control").orEmpty()
            val maxAge = MAX_AGE.find(control)?.groupValues?.get(1)?.toLongOrNull()
            val now = System.currentTimeMillis()
            val expires = when {
                control.contains("no-store", true) -> 0L
                control.contains("no-cache", true) -> now
                maxAge != null -> now + (maxAge - connection.getHeaderFieldInt("Age", 0)) * 1000L
                connection.expiration > 0 -> connection.expiration
                else -> now + 7L * 86_400_000
            }
            val etag = connection.getHeaderField("ETag") ?: cached?.etag.orEmpty()
            val modified = connection.lastModified.takeIf { it > 0 } ?: cached?.modified ?: 0
            return TileEntry(data, expires, modified, etag)
        } finally {
            connection.disconnect()
        }
    }

    fun clear(after: () -> Unit) {
        if (closed) return
        generation++
        memory.snapshot().keys.filterNot { it in wanted }.forEach { memory.remove(it) }
        reader.execute {
            disk.clear()
            if (!closed) after()
        }
    }

    fun close() {
        closed = true
        wanted = emptySet()
        reader.execute { downloads.shutdown() }
        reader.shutdown()
        memory.evictAll()
    }

    private companion object {
        val MAX_AGE = Regex("max-age=(\\d+)", RegexOption.IGNORE_CASE)
    }
}

private data class TileEntry(val data: ByteArray, val expires: Long, val modified: Long, val etag: String) {
    fun decode(): Bitmap? = BitmapFactory.decodeByteArray(data, 0, data.size,
        BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
}

/** Background workers only. One file per tile, including validators for conditional GETs. */
private class TileDirectory(private val dir: File) {
    @Volatile var limit = -1L
    @Volatile var bytes = 0L
        private set
    private var indexed = false
    private val sizes = LinkedHashMap<File, Long>(256, 0.75f, true)

    private fun file(key: Tile) = File(dir, (if (key.terrain) "topo_" else "") + "${key.z}_${key.x}_${key.y}")

    private fun index() {
        if (indexed) return
        val files = dir.listFiles().orEmpty().map { it to it.lastModified() }
        for ((file, _) in files.sortedBy { it.second }) {
            val size = file.length()
            sizes[file] = size
            bytes += size
        }
        indexed = true
    }

    @Synchronized fun resize() {
        index()
        trim()
    }

    @Synchronized fun clear() {
        index()
        trim(0)
    }

    private fun trim(maxBytes: Long = limit) {
        val iterator = sizes.iterator()
        while (bytes > maxBytes && iterator.hasNext()) {
            val (file, size) = iterator.next()
            if (file.delete() || !file.exists()) {
                iterator.remove()
                bytes -= size
            }
        }
    }

    @Synchronized fun read(key: Tile): TileEntry? {
        index()
        val path = file(key)
        if (sizes[path] == null) return null
        return try {
            path.setLastModified(System.currentTimeMillis())
            DataInputStream(path.inputStream().buffered()).use {
                val expires = it.readLong()
                val modified = it.readLong()
                val etag = it.readUTF()
                TileEntry(it.readBytes(), expires, modified, etag)
            }
        } catch (_: IOException) {
            bytes -= sizes.remove(path) ?: 0L
            path.delete()
            null
        }
    }

    @Synchronized fun write(key: Tile, entry: TileEntry, isCurrent: () -> Boolean) {
        if (limit <= 0 || !isCurrent()) return
        val path = file(key)
        val temp = File(dir, "incoming")
        try {
            dir.mkdirs()
            DataOutputStream(temp.outputStream().buffered()).use {
                it.writeLong(entry.expires)
                it.writeLong(entry.modified)
                it.writeUTF(entry.etag)
                it.write(entry.data)
            }
            if (temp.renameTo(path)) {
                val size = path.length()
                bytes += size - (sizes.put(path, size) ?: 0L)
                trim()
            }
        } catch (_: IOException) {
            // Disk pressure must not prevent a tile from being shown.
            temp.delete()
        }
    }
}
