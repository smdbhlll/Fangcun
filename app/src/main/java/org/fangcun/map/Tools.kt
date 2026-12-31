package org.fangcun.map

import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.text.SpannableString
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import java.security.MessageDigest
import java.util.Locale

private val Provider.privacy get() = when (this) {
    Provider.AMAP -> "https://lbs.amap.com/pages/privacy/"
    Provider.BAIDU -> "https://lbsyun.baidu.com/docs/pcsa/compliance/openprivacy"
    Provider.TENCENT -> "https://privacy.qq.com/document/preview/a10a8634f237464da9a95f4f07e73e40"
}
private val Provider.androidKeyName get() = if (this == Provider.BAIDU) "Android AK" else "Android Key"

fun MainActivity.toolsContent(body: LinearLayout) {
    when (page) {
        Page.STARS -> favoriteList(body)
        Page.TOOLS -> {
            header(body, "工具")
            body.entry(Icon.Locate, "卫星检测", "定位来源、北斗和卫星信号强度") { show(Page.SATELLITES) }
            body.entry(Icon.Car, "停车与寻车", store.parked?.detail ?: "查找停车场、记录停车位置") { parkingTools() }
            body.entry(Icon.Measure, "地图测距") { show(Page.MEASURE) }
            body.entry(Icon.Layers, "地图显示", "底图、站点密度、深色模式与缓存") { show(Page.STYLE) }
            body.entry(Icon.Swap, "切换 SDK", "地图、搜索与路线规划", store.provider?.label ?: "内置") { switchProvider() }
            body.entry(Icon.Settings, "设置", "地图服务 Key、外部地图") { show(Page.SETTINGS) }
            body.entry(Icon.Info, "关于方寸", "数据范围、隐私和许可") { show(Page.ABOUT) }
        }
        Page.STYLE -> {
            header(body, "地图显示")
            val provider = store.provider
            body.entry(Icon.Swap, provider?.let { "${it.label}地图" } ?: "内置地图", end = "切换 SDK") { switchProvider() }
            if (provider != null && store.supportsVector(provider)) {
                if (store.hasAndroidKey(provider) && store.hasWebKey(provider)) {
                    body.options(listOf("矢量地图", "静态地图"), if (store.vectorEnabled) 0 else 1) {
                        store.vectorEnabled = it == 0
                        render()
                    }
                } else if (!store.hasAndroidKey(provider)) {
                    body.entry(Icon.Layers, "启用${provider.label}矢量地图", "填写 ${provider.androidKeyName}") { editKey(provider, true) }
                }
            }
            if (provider != null && store.queryProvider == null) {
                body.entry(Icon.Route, "搜索和路线 · 内置", "填写${provider.label} Web 服务密钥可使用在线查询") { editKey(provider) }
            }
            if (provider == null) {
                val base = if (!tiles) 2 else if (map.terrain) 1 else 0
                body.options(listOf("街道", "地形", "离线线路图"), base) {
                    prefs.edit().putBoolean("tiles", it != 2).putBoolean("terrain", it == 1).apply()
                    styleMap()
                    render()
                }
                if (tiles) {
                    body.gap()
                    body.options(listOf("只看底图", "叠加公交线路"), if (lines) 1 else 0) {
                        prefs.edit().putBoolean("lines", it == 1).apply()
                        styleMap()
                        render()
                    }
                }
                if (map.terrain) body.note("地形图由 OpenTopoMap 提供，等高线与地貌细节随缩放级别变化。")
                cityEntry(body)
                offlineEntry(body)
                body.note("交通站点密度")
                body.options(listOf("精简", "详细"), if (dense) 1 else 0) {
                    prefs.edit().putBoolean("dense", it == 1).apply()
                    styleMap()
                    render()
                }
            }
            if (provider != null && store.vectorEnabled) {
                body.options(listOf("标准地图", "卫星地图"), if (map.satellite) 1 else 0) {
                    prefs.edit().putBoolean("satellite", it == 1).apply()
                    styleMap()
                    render()
                }
            }
            body.note("收藏标记")
            body.options(listOf("隐藏", "仅图标", "图标和名称"), prefs.getInt("markers", 2)) {
                prefs.edit().putInt("markers", it).apply()
                styleMap()
                render()
            }
            body.gap()
            body.options(listOf("隐藏停车位", "显示停车位"), if (map.showParked) 1 else 0) {
                prefs.edit().putBoolean("showParked", it == 1).apply()
                styleMap()
                render()
            }
            body.note("外观")
            body.options(listOf("跟随系统", "浅色", "深色"), themeIndex) {
                prefs.edit().putInt("theme", it).apply()
                styleMap()
                render()
            }
            if (provider != null && store.vectorEnabled) {
                body.note("实时路况")
                body.options(listOf("关闭", "显示路况"), if (map.showTraffic) 1 else 0) {
                    prefs.edit().putBoolean("traffic", it == 1).apply()
                    styleMap()
                    render()
                }
                body.note("${provider.label}矢量地图由 SDK 自动缓存，清理后需联网重新加载。")
                body.add(button("清理${provider.label}地图缓存", plain = true) {
                    map.clearVectorCache { success ->
                        toast(if (success) "已请求清理${provider.label}地图缓存" else "清理失败，请待地图加载完成后重试")
                    }
                })
                return
            }
            if (provider != null) {
                body.note("${provider.label}静态图按屏幕和缩放级别自动选择清晰度。当前图片仅在内存中保留，冷启动需联网。")
                return
            }
            body.note("街道和地形图缓存总上限 · MB")
            val limits = listOf(32, 64, 128, 256)
            body.options(limits.map { it.toString() }, limits.indexOf(cacheLimit)) {
                prefs.edit().putInt("cache", limits[it]).apply()
                styleMap()
                render()
            }
            body.gap()
            val size = String.format(Locale.CHINA, "%.1f MB", map.cachedBytes() / 1048576.0)
            body.add(button("清理缓存  ·  $size", plain = true) {
                map.clearCache {
                    if (!isDestroyed && page == Page.STYLE) {
                        toast("已清理在线底图缓存")
                        render()
                    }
                }
            })
        }
        Page.PICK -> {
            val pickAction = when (field) { Field.START -> "使用准星位置作为起点"; Field.END -> "使用准星位置作为终点"; else -> "使用准星位置" }
            header(body, when (field) { Field.START -> "选择起点"; Field.END -> "选择终点"; else -> "地图选点" })
            body.add(col().apply {
                background = shape(soft, 14)
                pad(12, 10)
                val titleView = label("地图选点", 15, ink, true).oneLine()
                val coordView = label(map.center.coords(), 12, secondary).oneLine()
                pickTitleLabel = titleView
                pickCoordLabel = coordView
                add(titleView)
                gap(3)
                add(coordView)
            })
            updatePickInfo()
            body.note("拖动地图对准中心准星，或直接点按目标位置。")
            body.add(button(pickAction, Icon.Pin, true) {
                choose(Place(pickTitleLabel?.text?.toString()?.takeIf { it.isNotBlank() } ?: "地图选点", map.center, city))
            })
        }
        Page.MEASURE -> {
            header(body, "测距")
            if (points.isEmpty()) body.note("在地图上依次点选，计算沿途各段的直线距离。") else {
                val meters = points.zipWithNext().sumOf { (a,b) -> a.distanceTo(b).toLong() }
                body.add(label("${points.size} 个点  ·  " + distance(meters.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), 18, accent, true))
                body.gap()
                body.add(row().apply {
                    add(button("撤销上一步") { points.removeAt(points.lastIndex); render() }, 0, WRAP, 1f)
                    gap()
                    add(button("重新测量") { points.clear(); render() }, 0, WRAP, 1f)
                })
            }
        }
        Page.SETTINGS -> settings(body)
        Page.ABOUT -> {
            header(body, "方寸")
            body.note("1.4.1  ·  MIT-NC 非商业许可")
            body.add(label("数据范围", 16, ink, true))
            body.note("内置 ${network?.cities?.size ?: 0} 座城市的部分轨道交通、部分地面公交、地铁出入口及地标。数据截至 2026-12-28，步行接驳按直线估算，未计实时班次和停运情况。")
            body.add(label("隐私", 16, ink, true))
            body.note("城市离线地图从 GitHub 下载所选城市的道路包，使用 © OpenStreetMap 贡献者提供的数据。离线驾车、自行车和步行路线均在本机计算。")
            body.note("搜索记录、收藏和密钥保留在本机。授权后自动定位，离开应用暂停。导航期间，方寸通过前台服务持续定位，直到导航结束。耳机播报使用系统语音引擎。")
            body.note("街道图和地形图分别向 OpenStreetMap 和 OpenTopoMap 请求图块，下载步行路网或站内通道时向 Overpass 发送所选中心和范围，加载车道时发送前段路线采样点。所在车道在本机估算。内置在线步行、自行车和驾车规划向 FOSSGIS 发送起终点。在线偏航重算会向路线服务发送当前位置和终点。离线步行和直线指引在本机计算。选择高德、百度或腾讯后，底图、附近站点、地点搜索和路线规划会向所选服务商发送地图中心、缩放级别、查询词、坐标或起终点。")
            for (p in Provider.entries) {
                body.entry(Icon.Link, "${p.label}地图 SDK 隐私政策", "在设置中删除对应 Android 密钥可撤回授权") {
                    open(Uri.parse(p.privacy))
                }
            }
            body.entry(Icon.Link, "© OpenStreetMap 贡献者", "地图和线路数据 · ODbL 1.0") {
                open(Uri.parse("https://www.openstreetmap.org/copyright"))
            }
            body.entry(Icon.Link, "地形图 · OpenTopoMap (CC BY-SA)", "地图数据 © OpenStreetMap 贡献者、SRTM") {
                open(Uri.parse("https://opentopomap.org/about"))
            }
            body.entry(Icon.Link, "步行、自行车与驾车路线 · OSRM", "FOSSGIS") { open(Uri.parse("https://routing.openstreetmap.de/about.html")) }
            body.entry(Icon.Link, "反馈地图问题") { open(Uri.parse("https://www.openstreetmap.org/fixthemap")) }
            body.entry(Icon.Info, "查看许可") {
                val license = assets.open("LICENSE").bufferedReader().use { it.readText() }
                AlertDialog.Builder(dialogContext()).setMessage(license).setPositiveButton("关闭", null).show().styleDialog()
            }
        }
        else -> Unit
    }
}

fun MainActivity.switchProvider() {
    val choices = listOf(null) + Provider.entries.filter(store::hasKey)
    val names = choices.map { (it?.label ?: "内置") + "地图" }.toTypedArray()
    AlertDialog.Builder(dialogContext()).setTitle("切换 SDK")
        .setSingleChoiceItems(names, choices.indexOf(store.provider)) { dialog, index ->
            dialog.dismiss()
            val provider = choices[index]
            if (provider != store.provider) {
                store.provider = provider
                if (page == Page.PLAN) calculate() else render()
            }
        }
        .setNeutralButton("设置") { _, _ -> show(Page.SETTINGS) }
        .setNegativeButton("取消", null).show().styleDialog()
}

private fun MainActivity.settings(body: LinearLayout) {
    header(body, "设置")
    body.entry(Icon.Bus, "下车提醒", "提前站数、提醒距离和震动") { rideAlerts() }
    body.note("原生地图")
    for (p in Provider.entries) {
        val nativeStatus = when {
            !store.supportsVector(p) -> "仅支持 ARM"
            p == store.provider && store.vectorEnabled -> "使用中"
            store.hasAndroidKey(p) -> "已保存"
            else -> "未设置"
        }
        body.entry(Icon.Layers, "${p.label}矢量地图", p.androidKeyName, nativeStatus) {
            if (store.supportsVector(p) || store.hasAndroidKey(p)) editKey(p, true)
            else toast("此架构可使用高德 Web 服务、百度或腾讯地图")
        }
    }
    body.note("内置地图可直接使用。三家矢量底图任选其一，密钥加密保存在本机。")
    body.note("Web 服务")
    for (p in Provider.entries) {
        val status = when {
            !store.hasWebKey(p) -> "未设置"
            p == store.provider -> "使用中"
            else -> "已保存"
        }
        body.entry(Icon.Route, p.label, if (p == Provider.BAIDU) "服务端 AK" else "Web 服务 Key",
            status) { editKey(p) }
    }
    body.note("搜索和路线优先使用同一服务商的 Web 密钥。仅配置 Android 密钥时，高德使用自带搜索，百度和腾讯使用方寸内置搜索和路线。电动自行车规划需要 Web 服务密钥。")
    body.note("外部路线链接")
    body.options(Provider.entries.map { it.label }, store.external.ordinal) {
        prefs.edit().putString("external", Provider.entries[it].name).apply()
        render()
    }
    body.note("路线页可直接打开对应地图，无需在方寸填写密钥。")
}

@Suppress("DEPRECATION")
private fun Context.signatureSha1(): String {
    val signer = if (Build.VERSION.SDK_INT >= 28) {
        packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.firstOrNull()
    } else packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
    return signer?.let { MessageDigest.getInstance("SHA-1").digest(it.toByteArray()) }
        ?.joinToString(":") { "%02X".format(it) }.orEmpty()
}

private fun MainActivity.editKey(p: Provider, native: Boolean = false) {
    val prompt = when {
        native -> "${p.label} ${p.androidKeyName}"
        p == Provider.BAIDU -> "百度服务端 AK"
        else -> "${p.label} Web 服务 Key"
    }
    val input = fieldView(prompt)
    input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    input.isSaveEnabled = false
    input.importantForAutofill = EditText.IMPORTANT_FOR_AUTOFILL_NO
    val existing = if (native) store.hasAndroidKey(p) else store.hasWebKey(p)
    val dialog = AlertDialog.Builder(dialogContext()).setTitle(prompt).setNegativeButton("取消", null)
    if (native) {
        val policy = "《${p.label}地图 SDK 隐私政策》"
        val purpose = if (p == Provider.AMAP) "展示底图、搜索和规划路线" else "展示底图"
        val queries = if (p == Provider.AMAP) "、查询内容及起终点" else ""
        val notice = SpannableString("${p.label} SDK 为$purpose，会处理设备标识、网络信息、地图区域及相关位置$queries，在本机缓存地图。删除密钥可撤回授权。\n$policy")
        notice.setSpan(URLSpan(p.privacy), notice.length - policy.length, notice.length, 0)
        val content = col().apply {
            pad(20, 8)
            fun copyBox(caption: String, value: String) = row().apply {
                background = shape(soft, 12)
                pad(12, 9)
                add(col().apply {
                    add(label(caption, 11, secondary))
                    gap(2)
                    add(label(value, 13, ink, true).oneLine().apply {
                        typeface = Typeface.MONOSPACE
                        setTextIsSelectable(true)
                    })
                }, 0, WRAP, 1f)
                gap(8)
                add(label("复制", 12, accent, true).apply {
                    background = shape(mint, 8)
                    pad(10, 6)
                    hit(8) { copyText(caption, value) }
                }, WRAP)
            }
            add(copyBox("包名", packageName))
            if (p != Provider.TENCENT) {
                gap(7)
                add(copyBox("签名 SHA1", signatureSha1()))
            }
            gap(10)
            add(label("", 13, secondary).apply { text = notice; movementMethod = LinkMovementMethod.getInstance() })
            gap(10)
            add(input)
        }
        dialog.setView(ScrollView(this).apply { addView(content) }).setPositiveButton("同意并启用", null)
    } else {
        dialog.setMessage(if (existing) "填写新密钥以替换已保存的密钥。" else "请开通静态地图、地点检索及所需的公交、步行、自行车、电动自行车和驾车规划权限。")
            .setView(paddedInput(input)).setPositiveButton("保存", null)
    }
    if (existing) dialog.setNeutralButton("删除密钥") { _, _ ->
        store.setKey(p, "", native)
        render()
        if (native) VectorLayer.revoke(this, p)
    }
    val shown = dialog.show().styleDialog(destructiveNeutral = existing)
    shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val value = input.text.toString().trim()
        if (value.isBlank()) {
            input.error = "请填写密钥"
            return@setOnClickListener
        }
        val first = Provider.entries.none(store::hasKey)
        if (runCatching { store.setKey(p, value, native) }.isFailure) {
            input.error = "系统密钥库无法保存，请重试"
            return@setOnClickListener
        }
        shown.dismiss()
        if (first && !native) store.provider = p
        toast(when {
            native -> "已启用${p.label}矢量地图"
            first -> "已保存并启用${p.label}"
            else -> "已保存${p.label}密钥"
        })
        render()
    }
}
