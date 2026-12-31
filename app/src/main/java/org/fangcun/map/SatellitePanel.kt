package org.fangcun.map

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import kotlin.math.roundToInt

internal data class Satellite(val system: Int, val id: Int, val strength: Float, val used: Boolean,
                              val frequencyHz: Float? = null) {
    // Frequency identifies a band, not the individual signal code transmitted on it.
    val beiDouBand: String? get() {
        if (system != GnssStatus.CONSTELLATION_BEIDOU || frequencyHz == null) return null
        return when (frequencyHz / 1_000_000f) {
            in 1560f..1562f -> "B1I"
            in 1574f..1576f -> "B1C"
            in 1175f..1178f -> "B2a"
            else -> null
        }
    }
    val name get() = when (system) {
        GnssStatus.CONSTELLATION_BEIDOU -> "北斗"
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "格洛纳斯"
        GnssStatus.CONSTELLATION_GALILEO -> "伽利略"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        GnssStatus.CONSTELLATION_IRNSS -> "NavIC"
        else -> "未知"
    }
}

internal class SatelliteReport(readings: List<Satellite>) {
    val usedBands = readings.filter { it.used }.mapNotNull { it.beiDouBand }.distinct().sorted()
    // A dual-frequency receiver can list the same spacecraft once per frequency.
    private val unique = readings.groupBy { it.system to it.id }.values.map { signals ->
        val strongest = signals.maxBy { it.strength }
        strongest.copy(used = signals.any { it.used })
    }
    val used = unique.count { it.used }
    val beidouUsed = unique.count { it.used && it.system == GnssStatus.CONSTELLATION_BEIDOU }
    val beidou = unique.count { it.system == GnssStatus.CONSTELLATION_BEIDOU }
    val signals by lazy {
        unique.sortedWith(
            compareByDescending<Satellite> { it.used }
                .thenByDescending { it.system == GnssStatus.CONSTELLATION_BEIDOU }
                .thenByDescending { it.strength.takeIf { s -> s.isFinite() } ?: -1f }
                .thenBy { it.system }.thenBy { it.id }
        )
    }
}

/** Reads the same position stream as the map. Refresh ages only while the panel is on screen. */
internal class SatellitePanel(private val host: MainActivity) : LinearLayout(host), Runnable {
    private val feed = host.app.positions
    private val source = host.label("", 14, host.secondary)
    private val precision = host.label("", 26, host.accent, true)
    private val direct = host.label("", 14)
    private val beidou = host.label("", 14, host.accent, true)
    private val policy = host.label("", 13, host.secondary)
    private val summary = listOf("可见卫星", "参与定位", "北斗参与 / 可见")
    private val totals = summary.map { host.label("", 20, host.ink, true).apply { gravity = Gravity.CENTER } }
    private val tip = host.label("", 14, host.secondary)
    private val request = host.button("开启定位", primary = true) {
        val access = host.position.access
        if (!host.locatable()) access.ensure { host.position.sync() }
        else access.openSettings(app = !host.precise())
    }
    private val caption = host.label("卫星信号  ·  载噪比 (dB-Hz)", 14, host.ink, true)
    private val list = host.col()
    private val rows = mutableListOf<SignalRow>()

    init {
        orientation = VERTICAL
        with(host) {
            gap(6)
            add(col().apply {
                background = shape(mint, 16)
                pad(16, 14)
                add(source)
                gap(4)
                add(precision)
                gap(7)
                add(direct)
                gap(6)
                add(beidou)
                gap(4)
                add(policy)
                if (feed.hasGps) {
                    gap(4)
                    add(label("卫星接收器  ·  " + (feed.receiverModel ?: "设备支持 GNSS"), 13, secondary))
                }
            })
            gap(12)
            add(row().apply {
                background = shape(soft, 16)
                pad(0, 13)
                summary.forEachIndexed { i, title ->
                    add(col().apply {
                        add(totals[i])
                        gap(4)
                        add(label(title, 12, secondary).apply { gravity = Gravity.CENTER })
                    }, 0, WRAP, 1f)
                }
            })
            add(tip.apply { pad(4, 12) })
            add(request)
            add(caption.apply { pad(4, 8) })
            add(list)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        removeCallbacks(this)
        if (visibility == VISIBLE) run()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(this)
        super.onDetachedFromWindow()
    }

    private fun Location.ageLabel(): String {
        val seconds = ageMillis() / 1000
        return if (seconds < 1) "刚刚" else "$seconds 秒前"
    }

    override fun run() {
        val precise = host.precise()
        val supported = feed.hasGps
        val enabled = supported && feed.gpsEnabled
        val current = feed.last?.takeIf { host.locatable() && it.ageMillis() < 30000 }
        val gps = feed.lastGps?.takeIf { precise && enabled && it.ageMillis() < 15000 }
        val report = feed.satellites?.takeIf { precise && enabled }
        val provider = when (current?.provider) {
            LocationManager.GPS_PROVIDER -> "卫星定位"
            LocationManager.NETWORK_PROVIDER -> "网络定位"
            "fused" -> "系统融合定位"
            else -> "系统定位"
        }
        source.text = if (current == null) "地图定位" else "地图采用$provider  ·  " + current.ageLabel()
        precision.text = when {
            !host.locatable() -> "未授权定位"
            !precise -> "大致位置"
            !feed.enabled -> "定位已关闭"
            current == null -> "等待定位"
            else -> current.precisionLabel()
        }
        direct.text = when {
            !supported -> "系统暂未提供 GNSS 定位通道"
            !enabled -> "卫星定位已关闭"
            !precise -> "卫星检测需要精确位置权限"
            gps == null -> "GNSS  ·  等待卫星定位"
            else -> "GNSS  " + gps.precisionLabel() + "  ·  " + gps.ageLabel()
        }
        totals[0].text = report?.signals?.size?.toString() ?: "—"
        totals[1].text = report?.used?.toString() ?: "—"
        totals[2].text = if (report == null) "—" else "${report.beidouUsed} / ${report.beidou}"
        beidou.text = when {
            !precise || !enabled -> "北斗与其他卫星由系统联合定位"
            feed.supportsBeiDou && (report == null || report.beidou == 0) -> "接收器支持北斗 · 等待北斗信号"
            report == null -> "北斗 · 等待系统报告卫星信号"
            report.beidou == 0 -> "北斗 · 本次搜星暂未报告北斗信号"
            report.beidouUsed == 0 -> "已接收北斗信号，当前定位暂未采用"
            feed.beiDouActive -> "地图采用卫星定位 · 北斗参与"
            else -> "近期卫星解算有北斗参与"
        }
        policy.text = buildString {
            append("精度相近时优先采用有北斗参与的卫星定位")
            if (report != null && report.usedBands.isNotEmpty()) {
                append("\n北斗参与频段 · " + report.usedBands.joinToString(" / "))
            }
            if (feed.xiaomi17ProMax) {
                append("\n小米 17 Pro Max · ")
                append(if (feed.fastGnss) "已请求每 0.5 秒更新" else "导航时优先请求高频定位")
                if (feed.fastGnss && gps != null && gps.ageMillis() < 3000) {
                    feed.gpsIntervalMillis?.let { append("\n最近两次卫星定位间隔 $it 毫秒") }
                }
            }
        }
        tip.text = when {
            !supported -> "此设备可使用系统提供的其他定位方式。"
            !precise -> "请允许方寸使用精确位置，以读取手机接收到的卫星信号。"
            !enabled -> "打开系统定位后即可自动搜星。"
            gps != null && gps.accuracy >= 25 -> "卫星定位本身的估计误差较大。请到室外开阔处，观察精度是否改善。"
            !feed.reporting -> "系统未开放卫星状态，暂时无法读取单颗卫星信号。"
            gps != null && (report == null || report.used == 0) -> "已收到卫星定位，系统暂未标明哪些卫星参与定位。"
            report == null || report.signals.isEmpty() -> "正在搜星。请移到室外开阔处，保持天空无遮挡。"
            report.used == 0 -> "已发现卫星，等待信号稳定后参与定位。"
            gps == null -> "已收到卫星信号，正在等待卫星定位结果。"
            else -> "± 表示系统估算的水平误差半径。"
        }
        request.visibility = if (supported && (!precise || !enabled)) VISIBLE else GONE
        request.contentDescription = if (!precise) "开启精确位置" else "开启系统定位"
        val signals = report?.signals.orEmpty()
        caption.visibility = if (signals.isEmpty()) GONE else VISIBLE
        while (rows.size < signals.size) {
            val row = SignalRow(host)
            rows.add(row)
            list.addView(row.view)
        }
        rows.forEachIndexed { index, row -> row.bind(signals.getOrNull(index)) }
        postDelayed(this, 1000)
    }
}

private class SignalBarView(private val host: MainActivity) : View(host) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var ratio = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }
    var fillColor = host.accent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2f
        paint.color = host.soft
        rect.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(rect, r, r, paint)
        if (ratio > 0f) {
            paint.color = fillColor
            val w = maxOf(h, width * ratio)
            rect.set(0f, 0f, w.coerceAtMost(width.toFloat()), h)
            canvas.drawRoundRect(rect, r, r, paint)
        }
    }
}

private class SignalRow(private val host: MainActivity) {
    private val name = with(host) {
        label("", 12, ink, true).oneLine().apply {
            gravity = Gravity.CENTER
            minWidth = dp(74)
            pad(7, 3)
        }
    }
    private val level = with(host) {
        label("", 13, ink, true).oneLine().apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(44)
        }
    }
    private val state = with(host) {
        label("", 12).oneLine().apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(46)
        }
    }
    private val meter = SignalBarView(host)
    val view = with(host) {
        row().apply {
            pad(4, 6)
            add(name, WRAP)
            gap(8)
            add(meter, 0, dp(8), 1f)
            gap(8)
            add(level, WRAP)
            gap(6)
            add(state, WRAP)
        }
    }
    fun bind(signal: Satellite?) {
        view.visibility = if (signal == null) LinearLayout.GONE else LinearLayout.VISIBLE
        if (signal == null) return
        val beidou = signal.system == GnssStatus.CONSTELLATION_BEIDOU
        val color = if (signal.used) host.accent else host.secondary
        val strength = signal.strength.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
        view.alpha = if (signal.used) 1f else 0.68f
        name.text = "${signal.name} ${signal.id}"
        name.background = host.shape(if (beidou && signal.used) host.mint else host.soft, 6)
        name.setTextColor(if (beidou && signal.used) host.accent else if (signal.used) host.ink else host.secondary)
        meter.ratio = (strength ?: 0) / 60f
        meter.fillColor = color
        level.text = strength?.let { "$it dB" } ?: "—"
        level.setTextColor(if (signal.used) host.ink else host.secondary)
        state.text = if (signal.used) "已参与" else "未参与"
        state.setTextColor(color)
    }
}
