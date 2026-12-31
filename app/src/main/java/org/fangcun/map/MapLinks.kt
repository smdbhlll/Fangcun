package org.fangcun.map

import android.content.Intent
import java.net.URI
import java.net.URLDecoder

private val linkPattern = Regex("(?:https?://|geo:)[^\\s<>【】]+", RegexOption.IGNORE_CASE)
internal fun containsMapLink(text: String) = linkPattern.containsMatchIn(text)

/** Resolve coordinates locally. A link without a coordinate must not become an online search. */
internal fun sharedPlace(text: String): Place? {
    if (text.length > 8192) return null
    for (match in linkPattern.findAll(text)) {
        val link = match.value.trimEnd('。', '，', '；', '！', '）', '》', '”', '」', '】')
        val place = runCatching { decodePlace(URI(link.replace("|", "%7C"))) }.getOrNull()
        if (place != null) return place
    }
    return null
}

private fun decodePlace(uri: URI): Place? {
    fun decode(s: String) = URLDecoder.decode(s, "UTF-8")
    val geo = uri.scheme.equals("geo", true)
    val host = uri.host?.lowercase().orEmpty()
    fun domain(suffix: String) = host == suffix || host.endsWith(".$suffix")
    val query = if (geo) uri.rawSchemeSpecificPart.substringAfter('?', "") else uri.rawQuery.orEmpty()
    val params = query.split('&').associate { it.substringBefore('=').lowercase() to decode(it.substringAfter('=', "")) }
    var name = params["name"] ?: params["title"] ?: params["to"].orEmpty()
    var provider: Provider? = null
    var reverse = false
    val location = when {
        geo -> params["q"] ?: decode(uri.rawSchemeSpecificPart.substringBefore('?')).substringBefore(';')
        domain("openstreetmap.org") -> {
            if ("mlat" in params && "mlon" in params) "${params["mlat"]},${params["mlon"]}"
            else {
                val parts = uri.fragment?.substringAfter("map=", "")?.split('/') ?: return null
                if (parts.size < 3) return null
                "${parts[1]},${parts[2]}"
            }
        }
        domain("amap.com") || domain("autonavi.com") -> {
            provider = Provider.AMAP
            val target = params["position"] ?: params["to"]
            reverse = target != null
            if (target != null && target.count { it == ',' } >= 2) name = target.split(',', limit = 3)[2]
            target ?: params["q"] ?: "${params["lat"]},${params["lon"] ?: params["lng"]}"
        }
        domain("map.baidu.com") -> {
            provider = when (params["coord_type"]?.lowercase()) {
                "wgs84", "wgs84ll" -> null
                "gcj02", "gcj02ll" -> Provider.AMAP
                null, "bd09ll" -> Provider.BAIDU
                else -> return null
            }
            val target = params["location"] ?: params["destination"] ?: return null
            if ("|name:" in target) name = target.substringAfter("|name:")
            target.removePrefix("latlng:").substringBefore('|')
        }
        domain("map.qq.com") -> {
            provider = when (params["coord_type"]) {
                "1" -> null
                "3" -> Provider.BAIDU
                null, "5" -> Provider.TENCENT
                else -> return null
            }
            val marker = params["marker"].orEmpty()
            if ("title:" in marker) name = marker.substringAfter("title:").substringBefore(';')
            params["tocoord"] ?: params["coord"] ?: marker.substringAfter("coord:", "").substringBefore(';')
        }
        else -> return null
    }
    if ('(' in location) name = location.substringAfter('(').substringBefore(')')
    val parts = location.substringBefore('(').split(',', limit = 3)
    if (parts.size < 2) return null
    val lat = parts[if (reverse) 1 else 0].toDoubleOrNull() ?: return null
    val lon = parts[if (reverse) 0 else 1].toDoubleOrNull() ?: return null
    if (lat !in -85.0..85.0 || lon !in -180.0..180.0) return null
    val raw = Point(lat, lon)
    val point = when (provider) {
        null -> raw
        Provider.BAIDU -> Coords.unproject(Coords.sdkToMap(raw, provider), provider)
        else -> Coords.fromGcj(raw)
    }
    if (point.lat !in -85.0..85.0 || point.lon !in -180.0..180.0) return null
    return Place(name.trim().take(80).ifBlank { "分享地点" }, point, detail = "地图分享")
}

internal fun MainActivity.receiveLocation(intent: Intent) {
    val text = when (intent.action) {
        Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        Intent.ACTION_VIEW -> intent.dataString
        else -> return
    }
    val place = text?.let(::sharedPlace) ?: return toast("请分享包含坐标的地图链接")
    if (page != Page.HOME) {
        hideKeyboard()
        routeRevision++
        points.clear()
        show(Page.HOME)
    }
    position.pan()
    select(place)
}
