package org.fangcun.map

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

private const val AMAP_API = "https://restapi.amap.com/v3"
private const val BAIDU_API = "https://api.map.baidu.com"
private const val TENCENT_API = "https://apis.map.qq.com/ws"

enum class Provider(val label: String) { AMAP("高德"), BAIDU("百度"), TENCENT("腾讯") }

/** Synchronous client. Call from a worker thread after the user selects a service. */
interface MapService {
    fun parking(center: Point): List<Place>
    fun nearbyStops(center: Point): List<Place>
    fun search(query: String, center: Point, city: String): List<Place>
    fun routes(start: Place, end: Place, city: String, mode: RouteMode,
               preference: RoutePreference = RoutePreference.DEFAULT): List<Journey>
}

class Online(val provider: Provider, val key: String) : MapService {
    internal fun mapUrl(window: MapWindow): URL {
        require(provider == window.provider)
        val level = window.level.toString()
        val scale = window.scale.toString()
        val size = "${window.width}*${window.height}"
        val center = coord(window.center, longitudeFirst = provider != Provider.TENCENT)
        return when (provider) {
            Provider.AMAP -> url("$AMAP_API/staticmap", mapOf(
                "location" to center, "zoom" to level, "size" to size, "scale" to scale
            ))
            Provider.BAIDU -> url("$BAIDU_API/staticimage/v2", mapOf(
                "center" to center, "coordtype" to "gcj02ll",
                // Baidu's scaler doubles the bitmap without adjusting the zoom.
                "zoom" to if (window.scale == 2) (window.level + 1).toString() else level,
                "width" to window.width.toString(), "height" to window.height.toString(), "scaler" to scale
            ))
            Provider.TENCENT -> url("$TENCENT_API/staticmap/v2/", mapOf(
                "center" to center, "zoom" to level, "size" to size, "maptype" to "roadmap", "scale" to scale
            ))
        }
    }

    internal fun mapImage(window: MapWindow): ByteArray {
        val bytes = download(mapUrl(window)) { stream ->
            val data = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (data.size() + count > 6 * 1024 * 1024) throw IOException()
                data.write(buffer, 0, count)
            }
            data.toByteArray()
        }
        // Authentication errors can be JSON with status 200 and even a text/html content type.
        if (bytes.size <= 8192 && bytes.decodeToString().trimStart().startsWith("{")) {
            parseResponse(bytes.decodeToString())
            throw IOException("${provider.label}未返回地图，请检查静态地图权限")
        }
        return bytes
    }

    override fun parking(center: Point): List<Place> {
        val location = coord(center)
        val response = when (provider) {
            Provider.AMAP -> get("$AMAP_API/place/around", mapOf("location" to location, "types" to "150900",
                "keywords" to "停车场", "radius" to "3000", "sortrule" to "distance", "offset" to "15"))
            Provider.BAIDU -> get("$BAIDU_API/place/v3/around", mapOf("location" to location, "coord_type" to "2",
                "ret_coordtype" to "gcj02ll", "query" to "停车场", "radius" to "3000", "radius_limit" to "true", "page_size" to "15"))
            Provider.TENCENT -> get("$TENCENT_API/place/v1/search", mapOf("boundary" to "nearby($location,3000,0)",
                "keyword" to "停车场", "orderby" to "_distance", "page_size" to "15"))
        }
        return parsePlaces(response)
    }

    override fun nearbyStops(center: Point): List<Place> {
        val location = coord(center)
        val response = when (provider) {
            Provider.AMAP -> get("$AMAP_API/place/around", mapOf(
                "location" to location, "types" to "150500|150700", "radius" to "1000",
                "sortrule" to "distance", "offset" to "8"
            ))
            Provider.BAIDU -> get("$BAIDU_API/place/v3/around", mapOf(
                "location" to location, "coord_type" to "2", "ret_coordtype" to "gcj02ll",
                "query" to "公交站\$地铁站", "radius" to "1000", "radius_limit" to "true", "page_size" to "8"
            ))
            Provider.TENCENT -> get("$TENCENT_API/place/v1/search", mapOf(
                "boundary" to "nearby($location,1000,0)", "keyword" to "车站", "filter" to "category=公交车站,地铁站",
                "orderby" to "_distance", "page_size" to "8"
            ))
        }
        return parsePlaces(response).filter { center.distanceTo(it.point) <= 1000 }.sortedBy { it.point.distanceTo(center) }.take(8)
    }

    override fun search(query: String, center: Point, city: String): List<Place> {
        if (query.isBlank()) return emptyList()
        val region = city.ifBlank { "全国" }
        val response = when (provider) {
            Provider.AMAP -> get("$AMAP_API/place/text", mapOf(
                "keywords" to query.trim(), "city" to city, "offset" to "20"
            ))
            Provider.BAIDU -> get("$BAIDU_API/place/v3/region", mapOf(
                "query" to query.trim(), "region" to region, "ret_coordtype" to "gcj02ll",
                "page_size" to "20", "output" to "json"
            ))
            Provider.TENCENT -> get("$TENCENT_API/place/v1/search", mapOf(
                "keyword" to query.trim(), "boundary" to "region($region,1,${coord(center)})",
                "page_size" to "20"
            ))
        }
        return parsePlaces(response)
    }

    override fun routes(start: Place, end: Place, city: String, mode: RouteMode,
                        preference: RoutePreference): List<Journey> {
        val response = get(routeUrl(start, end, city, mode, preference))
        return preference.rank(parseJourneys(provider, response, mode))
    }

    internal fun routeUrl(start: Place, end: Place, city: String, mode: RouteMode, preference: RoutePreference): URL {
        val profile = when (mode) {
            RouteMode.WALK -> "walking"
            RouteMode.DRIVE -> "driving"
            RouteMode.TRANSIT -> "transit"
            RouteMode.BIKE -> if (provider == Provider.BAIDU) "riding" else "bicycling"
            RouteMode.EBIKE -> when (provider) {
                Provider.AMAP -> "electrobike"
                Provider.BAIDU -> "riding"
                Provider.TENCENT -> "ebicycling"
            }
        }
        val from = coord(start.point)
        val to = coord(end.point)
        return when (provider) {
            Provider.AMAP -> {
                val params = mutableMapOf("origin" to from, "destination" to to)
                if (mode.cycling) {
                    params["show_fields"] = "cost,navi,polyline"
                    params["alternative_route"] = "3"
                    return url("https://restapi.amap.com/v5/direction/$profile", params)
                }
                if (mode == RouteMode.DRIVE) {
                    params["extensions"] = "all"
                    params["strategy"] = when (preference) {
                        RoutePreference.DEFAULT -> "10"
                        RoutePreference.AVOID -> "12"
                        else -> "11"
                    }
                }
                if (mode != RouteMode.TRANSIT) return url("$AMAP_API/direction/$profile", params)
                val originCity = start.city.ifBlank { city }
                if (originCity.isBlank()) throw IOException("请先选择出发城市")
                params["city"] = originCity
                params["extensions"] = "all"
                params["strategy"] = when (preference) {
                    RoutePreference.FEWER_TRANSFERS -> "2"
                    RoutePreference.LESS_WALK -> "3"
                    else -> "0"
                }
                if (end.city.isNotBlank() && end.city.removeSuffix("市") != originCity.removeSuffix("市")) {
                    params["cityd"] = end.city
                }
                url("$AMAP_API/direction/transit/integrated", params)
            }
            Provider.BAIDU -> {
                val params = mutableMapOf("origin" to from, "destination" to to,
                    "coord_type" to "gcj02", "ret_coordtype" to "gcj02")
                if (mode.cycling) params["riding_type"] = if (mode == RouteMode.EBIKE) "1" else "0"
                if (mode == RouteMode.DRIVE) {
                    params["alternatives"] = "1"
                    params["tactics"] = when (preference) {
                        RoutePreference.SHORT -> "12"
                        RoutePreference.FAST -> "13"
                        RoutePreference.AVOID -> "5"
                        else -> "0"
                    }
                }
                url("$BAIDU_API/direction/v2/$profile", params)
            }
            Provider.TENCENT -> {
                val params = mutableMapOf("from" to from, "to" to to)
                if (mode == RouteMode.TRANSIT) {
                    params["price_unit"] = "1"
                    params["added_fields"] = "line_color"
                    params["policy"] = when (preference) {
                        RoutePreference.FEWER_TRANSFERS -> "LEAST_TRANSFER"
                        RoutePreference.LESS_WALK -> "LEAST_WALKING"
                        RoutePreference.FAST -> "LEAST_TIME"
                        else -> "RECOMMEND"
                    }
                } else if (mode == RouteMode.DRIVE) {
                    params["policy"] = when (preference) {
                        RoutePreference.SHORT -> "SHORT_DISTANCE"
                        RoutePreference.AVOID -> "LEAST_TIME,REAL_TRAFFIC"
                        else -> "LEAST_TIME"
                    }
                    params["get_speed"] = "1"
                }
                url("$TENCENT_API/direction/v1/$profile/", params)
            }
        }
    }

    private fun coord(point: Point, longitudeFirst: Boolean = provider == Provider.AMAP): String {
        val p = Coords.toGcj(point)
        return if (longitudeFirst) String.format(Locale.US, "%.6f,%.6f", p.lon, p.lat)
        else String.format(Locale.US, "%.6f,%.6f", p.lat, p.lon)
    }

    private fun url(endpoint: String, params: Map<String, String>): URL {
        if (key.isBlank()) throw IOException("请先填写${provider.label}的 Web 服务密钥")
        val auth = if (provider == Provider.BAIDU) "ak" else "key"
        val query = (params + (auth to key.trim())).entries.filter { it.value.isNotBlank() }
            .joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, "UTF-8")}" }
        return URL("$endpoint?$query")
    }

    private fun get(endpoint: String, params: Map<String, String>) = get(url(endpoint, params))

    private fun get(url: URL): JSONObject {
        val body = download(url) { stream ->
            val reader = stream.bufferedReader(Charsets.UTF_8)
            val data = StringBuilder()
            val buffer = CharArray(8192)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                if (data.length + count > 4 * 1024 * 1024) throw IOException()
                data.append(buffer, 0, count)
            }
            data.toString()
        }
        return parseResponse(body)
    }

    internal fun parseResponse(body: String): JSONObject {
        val label = provider.label
        val response = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw IOException("${label}返回的数据格式异常")
        }
        val status = response.optInt("status", -1)
        if (status == (if (provider == Provider.AMAP) 1 else 0)) return response
        val code = if (provider == Provider.AMAP) response.optInt("infocode", status) else status
        when (provider) {
            Provider.AMAP -> when (code) {
                20800 -> throw IOException("高德暂不支持起点或终点所在区域")
                20801, 20802 -> return JSONObject()
                20803 -> throw IOException("起终点相距过远，请缩短路线")
            }
            Provider.BAIDU -> when (code) {
                1001, 2001 -> return JSONObject()
                1002 -> throw IOException("百度暂不支持该跨区域路线")
            }
            Provider.TENCENT -> when (code) {
                326 -> throw IOException("起终点相距过近")
                328, 329, 377, 378, 379 -> return JSONObject()
                373 -> throw IOException("起终点相距过远，请缩短路线")
                374 -> throw IOException("请检查起终点坐标")
            }
        }
        throw IOException("${label}请求失败（$code），请检查 Web 服务密钥、权限及配额")
    }

    private fun <T> download(url: URL, read: (InputStream) -> T): T {
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 6_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            if (connection.responseCode !in 200..299) throw IOException()
            return connection.inputStream.use(read)
        } catch (_: SocketTimeoutException) {
            throw IOException("${provider.label}请求超时，请重试")
        } catch (_: IOException) {
            // Network exceptions can echo the full URL including the key.
            throw IOException("无法连接${provider.label}，请检查网络后重试")
        } finally {
            connection.disconnect()
        }
    }

    internal fun parsePlaces(response: JSONObject): List<Place> {
        val field = when (provider) {
            Provider.AMAP -> "pois"
            Provider.BAIDU -> "results"
            Provider.TENCENT -> "data"
        }
        return response.objects(field).mapNotNull { poi ->
            val name = poi.text("name").ifBlank { poi.text("title") }
            if (name.isBlank()) return@mapNotNull null
            val location = poi.optJSONObject("location")
            val point = if (location != null) {
                gcjPoint(location.optDouble("lat"), location.optDouble("lng"))
            } else parseLngLat(poi.text("location"))
            if (point == null) return@mapNotNull null
            val city = when (provider) {
                Provider.AMAP -> poi.text("cityname")
                Provider.BAIDU -> poi.text("city")
                Provider.TENCENT -> poi.optJSONObject("ad_info").text("city")
            }
            val region = when (provider) {
                Provider.AMAP -> Region(poi.text("pname"), city, poi.text("adname"))
                Provider.BAIDU -> Region(poi.text("province"), city, poi.text("area"))
                Provider.TENCENT -> {
                    val info = poi.optJSONObject("ad_info")
                    Region(info.text("province"), city, info.text("district"))
                }
            }
            Place(name, point, city.removeSuffix("市"), poi.text("address"), region)
        }
    }
}
