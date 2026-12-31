package org.fangcun.map

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Storage(context: Context) {
    private val app = context.applicationContext
    val prefs = context.getSharedPreferences("fangcun", Context.MODE_PRIVATE)
    var favorites = read("favorites")
        private set
    var history = read("history")
        private set
    var parked: Place? = read("parking").firstOrNull()
        private set
    fun saveParking(place: Place?) {
        save("parking", listOfNotNull(place))
        parked = place
    }
    var provider: Provider?
        get() = Provider.entries.find { it.name == prefs.getString("provider", null) && hasKey(it) }
        set(value) { prefs.edit().putString("provider", value?.name).apply() }
    var mapKeyRevision = 0
        private set
    val external get() = Provider.entries.find { it.name == prefs.getString("external", null) } ?: provider ?: Provider.AMAP

    fun saveFavorite(p: Place, remove: Boolean = false) {
        val result = favorites.filterNot { it.point == p.point }
        favorites = if (remove) result else listOf(p) + result
        save("favorites", favorites)
    }

    fun remember(p: Place?) {
        history = if (p == null) emptyList() else (listOf(p) + history.filterNot { it.point == p.point }).take(20)
        save("history", history)
    }

    private fun read(key: String): List<Place> {
        val list = runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrNull() ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            runCatching {
                Place(item.getString("name"), Point(item.getDouble("lat"), item.getDouble("lon")),
                    item.optString("city"), item.optString("detail"),
                    Region(item.optString("province"), item.optString("regionCity"), item.optString("district")),
                    marker = Marker(item.optString("group"),
                        markerIcons.find { it.name == item.optString("icon") } ?: Icon.Star,
                        item.optInt("color", Marker().color)))
            }.getOrNull()
        }
    }

    private fun save(key: String, items: List<Place>) {
        val list = JSONArray()
        for (p in items) {
            val item = JSONObject().put("name", p.name).put("lat", p.point.lat).put("lon", p.point.lon)
                .put("city", p.city).put("detail", p.detail).put("province", p.region.province)
                .put("regionCity", p.region.city).put("district", p.region.district)
            if (key == "favorites") item.put("group", p.marker.group)
                .put("icon", p.marker.icon.name).put("color", p.marker.color)
            list.put(item)
        }
        prefs.edit().putString(key, list.toString()).apply()
    }

    // This AMap release ships ARM libraries only. Use the ABI chosen for this installation,
    // including translated Android environments that advertise several ABIs.
    fun supportsVector(p: Provider) = p != Provider.AMAP ||
        !app.applicationInfo.nativeLibraryDir.substringAfterLast('/').startsWith("x86")
    fun hasAndroidKey(p: Provider) = prefs.contains("token_${p.name}_ANDROID")
    fun hasWebKey(p: Provider) = prefs.contains("token_" + p.name)
    fun hasKey(p: Provider) = hasWebKey(p) || (supportsVector(p) && hasAndroidKey(p))
    val queryProvider get() = provider?.takeIf { hasWebKey(it) || it == Provider.AMAP }

    private val Provider.vectorPreference get() = name.lowercase() + "Vector"
    var vectorEnabled: Boolean
        get() {
            val p = provider ?: return false
            return supportsVector(p) && hasAndroidKey(p) &&
                (!hasWebKey(p) || prefs.getBoolean(p.vectorPreference, true))
        }
        set(value) { provider?.let { prefs.edit().putBoolean(it.vectorPreference, value).apply() } }

    private fun cipherKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "fangcun.services"
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    @Synchronized fun setKey(p: Provider, value: String, android: Boolean = false) {
        val name = if (android) "${p.name}_ANDROID" else p.name
        val active = provider == p
        val editor = prefs.edit()
        if (value.isBlank()) {
            editor.remove("token_" + name)
            val otherKey = if (android) hasWebKey(p) else hasAndroidKey(p) && supportsVector(p)
            if (active && !otherKey) editor.remove("provider")
            if (android) editor.remove(p.vectorPreference)
        } else {
            editor.putString("token_" + name, encrypt(name, value))
            if (android) editor.putBoolean(p.vectorPreference, true).putString("provider", p.name)
        }
        editor.apply()
        if (active && (android || !vectorEnabled)) mapKeyRevision++
    }

    private fun encrypt(name: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, cipherKey())
        cipher.updateAAD(name.toByteArray())
        val result = cipher.iv + cipher.doFinal(value.toByteArray())
        return Base64.encodeToString(result, Base64.NO_WRAP)
    }

    @Synchronized private fun readKey(name: String): String {
        val value = prefs.getString("token_" + name, null) ?: error("请先填写服务密钥")
        return runCatching {
            val bytes = Base64.decode(value, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, cipherKey(), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        }.getOrElse { error("无法读取服务密钥，请在设置中重新填写") }
    }

    internal fun androidKey(p: Provider) = readKey("${p.name}_ANDROID")
    internal fun web(p: Provider) = Online(p, readKey(p.name))

    internal fun online(p: Provider): MapService =
        if (p == Provider.AMAP && !hasWebKey(p) && hasAndroidKey(p)) AmapServices(app, androidKey(p))
        else web(p)
}
