package org.fangcun.map

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

enum class Icon(val path: String) {
    Bike("M5 13a4 4 0 1 0 0 8a4 4 0 1 0 0 -8M19 13a4 4 0 1 0 0 8a4 4 0 1 0 0 -8M5 17L9 9H16L12 17H5M12 17L8 6M6 6H10M19 17L15 4H18"),
    Car("M4 10L6 5Q6 4 8 4H16Q18 4 18 5L20 10M4 10H20L22 13V18H2V13ZM5 18V21M19 18V21M6 14H8M16 14H18"),
    Compass("M12 2L21 21L12 16L3 21Z M12 2V16"),
    Straight("M12 21V3M4 11L12 3L20 11"),
    TurnLeft("M18 21V12Q18 8 14 8H3M9 2L3 8L9 14"),
    TurnRight("M6 21V12Q6 8 10 8H21M15 2L21 8L15 14"),
    UTurn("M6 21V9A6 6 0 0 1 18 9V18M13 13L18 18L23 13"),
    Search("M10.5 3a7.5 7.5 0 1 0 0 15a7.5 7.5 0 1 0 0 -15 M16 16L21 21"),
    Back("M19 12H5M12 5L5 12L12 19"),
    Down("M6 9L12 15L18 9"),
    Next("M9 5L16 12L9 19"),
    Close("M6 6L18 18M6 18L18 6"),
    Layers("M12 3L22 8L12 13L2 8Z M2 12L12 17L22 12M2 16L12 21L22 16"),
    Locate("M12 4A8 8 0 1 0 12 20A8 8 0 1 0 12 4 M12 10A2 2 0 1 0 12 14A2 2 0 1 0 12 10M12 2V4M2 12H4M12 20V22M20 12H22"),
    Plus("M5 12H19M12 5V19"), Minus("M5 12H19"),
    Star("M12 2L15 8.5L22 9.2L17 14L18.3 21L12 17.5L5.7 21L7 14L2 9.2L9 8.5Z"),
    Tools("M4 4H10V10H4Z M14 4H20V10H14Z M4 14H10V20H4Z M14 17H20M17 14V20"),
    Route("M5 20V15Q5 11 9 11H15Q19 11 19 7V3M15 7L19 3L23 7 M2 18A3 3 0 1 0 8 18A3 3 0 1 0 2 18 M4 5H9M6.5 2.5V7.5"),
    Swap("M7 20V4L3 8M17 4V20L21 16"),
    Settings("M3 6H7M11 6H21M3 12H13M17 12H21M3 18H7M11 18H21M7 4H11V8H7ZM13 10H17V14H13ZM7 16H11V20H7Z"),
    Pin("M12 22C10 19 4 14 4 10A8 8 0 0 1 20 10C20 14 14 19 12 22Z M12 7A3 3 0 1 0 12 13A3 3 0 1 0 12 7"),
    Metro("M5 15V6Q5 3 9 3H15Q19 3 19 6V15Q19 18 16 18H8Q5 18 5 15Z M5 11H19M6 6H18M8 14.5H9M15 14.5H16M9 18L6 21M15 18L18 21"),
    Bus("M4 17V6Q4 3 8 3H16Q20 3 20 6V17Q20 19 18 19H6Q4 19 4 17Z M4 12H20M4 6H20M7 15.5H8M16 15.5H17M7 19V21M17 19V21M2 8V11M22 8V11"),
    Walk("M14 2a1.65 1.65 0 1 0 0 3.3a1.65 1.65 0 1 0 0 -3.3M6 13L7 9L12 7L15 11L19 12M12 7L10 14L15 17L16 22M10 14L8 19L4 21"),
    Measure("M3 16L16 3L21 8L8 21Z M13 6L16 9M10 9L12 11M7 12L10 15"),
    Clock("M12 3A9 9 0 1 0 12 21A9 9 0 1 0 12 3M12 7V12L16 14"),
    Share("M12 15V3M8 7L12 3L16 7M5 11V20H19V11"),
    Check("M4 12L10 18L20 6"),
    Link("M13 4H20V11M20 4L10 14M9 5H4V20H19V15"),
    Dot("M12 7A5 5 0 1 0 12 17A5 5 0 1 0 12 7"),
    Info("M12 3A9 9 0 1 0 12 21A9 9 0 1 0 12 3M12 11V16M12 7.5V8"),
    Copy("M9 9H19V20H9Z M15 9V5H5V15H9"),
    Headphones("M4 16V12A8 8 0 0 1 20 12V16M4 14H7V20H4ZM17 14H20V20H17Z")
}

abstract class Ui : ComponentActivity() {
    var dark = false
    val paper get() = color(0xFFFFFF, 0x192D2B)
    val ink get() = color(0x142C29, 0xEFFAF7)
    val secondary get() = color(0x526B68, 0xAAC2BE)
    val accent get() = color(0x006F5F, 0x71E6C8)
    val mint get() = color(0xE3F5EF, 0x1F4943)
    val soft get() = color(0xF2F6F5, 0x233A37)
    val coral get() = color(0xCF5133, 0xFF9A86)
    val dangerBg get() = color(0xFDECE8, 0x3A2422)
    val border get() = if (dark) 0x28AAE8D7 else 0x16142C29
    val jade = 0xFF007665.toInt()
    fun color(day: Int, night: Int) = (if (dark) night else day) or Color.BLACK
    fun dp(d: Int) = (d * resources.displayMetrics.density).roundToInt()
    fun dialogContext(): Context = ContextThemeWrapper(this,
        if (dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert)
    fun AlertDialog.styleDialog(destructiveNeutral: Boolean = false): AlertDialog = apply {
        window?.setBackgroundDrawable(shape(paper, 20, if (dark) border else 0, 1f))
        getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
        getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(secondary)
        getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(if (destructiveNeutral) coral else accent)
    }
    fun copyText(name: String, value: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(name, value))
        toast("已复制$name")
    }
    fun shape(fill: Int, radius: Int = 14, strokeColor: Int = 0, strokeWidthDp: Float = 1f) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != 0) setStroke((strokeWidthDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1), strokeColor)
    }
    fun View.hit(radius: Int = 14, action: () -> Unit) {
        val ripple = if (dark) 0x3371E6C8 else 0x26609282
        foreground = RippleDrawable(ColorStateList.valueOf(ripple), null, shape(Color.WHITE, radius))
        isFocusable = true
        setOnClickListener { action() }
    }
    fun View.pad(x: Int, y: Int = x) = setPadding(dp(x), dp(y), dp(x), dp(y))
    fun View.card(radius: Int = 18) {
        background = shape(paper, radius, if (dark) border else 0, 1f)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = dp(5).toFloat()
        isClickable = true
    }
    fun paddedInput(view: View) = col().apply {
        pad(20, 8)
        add(view)
    }
    fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun LinearLayout.add(view: View, width: Int = MATCH, height: Int = WRAP, weight: Float = 0f) {
        addView(view, LinearLayout.LayoutParams(width, height, weight))
    }
    fun LinearLayout.gap(size: Int = 8) {
        if (orientation == LinearLayout.VERTICAL) add(Space(context), 1, dp(size))
        else add(Space(context), dp(size), 1)
    }
    fun label(value: String, size: Int = 15, tone: Int = ink, bold: Boolean = false) = TextView(this).apply {
        text = value
        setTextColor(tone)
        textSize = size.toFloat()
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
        setLineSpacing(dp(3).toFloat(), 1f)
    }
    fun TextView.oneLine(): TextView = apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    fun glyph(icon: Icon, tone: Int = ink, size: Int = 22): View = object : View(this@Ui) {
        val path = PathParser.createPathFromPathData(icon.path)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tone
        }
        override fun onDraw(canvas: Canvas) {
            val side = dp(size)
            canvas.translate((width - side) / 2f, (height - side) / 2f)
            canvas.scale(side / 24f, side / 24f)
            canvas.drawPath(path, paint)
        }
    }
    fun iconButton(icon: Icon, desc: String, tone: Int = ink, action: () -> Unit) = glyph(icon, tone).apply {
        contentDescription = desc
        hit(14, action)
    }
    fun button(title: String, icon: Icon? = null, primary: Boolean = false, plain: Boolean = false,
               danger: Boolean = false, action: () -> Unit) = row().apply {
        val tone = when {
            primary -> Color.WHITE
            danger -> coral
            plain -> ink
            else -> accent
        }
        if (!plain) background = shape(when {
            primary -> jade
            danger -> dangerBg
            else -> mint
        }, 14)
        gravity = Gravity.CENTER
        minimumHeight = dp(46)
        pad(10, 6)
        if (icon != null) {
            add(glyph(icon, tone, 20), dp(21), dp(24))
            gap(5)
        }
        add(label(title, 15, tone, true).oneLine(), WRAP)
        hit(14, action)
    }
    fun LinearLayout.dragHandle() {
        add(row().apply {
            gravity = Gravity.CENTER
            pad(0, 2)
            add(View(context).apply { background = shape(if (dark) 0x4DAAC2BE else 0x45526B68, 2) }, dp(36), dp(4))
        })
        gap(4)
    }
    fun LinearLayout.loadingNote(text: String) {
        add(row().apply {
            pad(4, 10)
            add(ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                indeterminateTintList = ColorStateList.valueOf(accent)
            }, dp(16), dp(16))
            gap(8)
            add(label(text, 13, secondary), 0, WRAP, 1f)
        })
    }
    fun LinearLayout.note(text: String) {
        add(label(text, 13, secondary).apply { pad(4, 9) })
    }
    fun LinearLayout.entry(icon: Icon, title: String, detail: String = "", end: String = "",
                           selected: Boolean = false, iconColor: Int = accent, onLongPress: (() -> Unit)? = null, action: () -> Unit) {
        add(row().apply {
            pad(4, 9)
            minimumHeight = dp(53)
            add(glyph(icon, iconColor, 21), dp(26), dp(32))
            gap(10)
            add(col().apply {
                add(label(title, 16, ink, true).oneLine())
                if (detail.isNotEmpty()) {
                    gap(3)
                    add(label(detail, 13, secondary).oneLine())
                }
            }, 0, WRAP, 1f)
            if (end.isNotEmpty()) add(label(end, 13, secondary).oneLine(), WRAP)
            gap(4)
            add(glyph(if (selected) Icon.Check else Icon.Next, if (selected) accent else secondary, 17), dp(18), dp(22))
            hit(12, action)
            if (onLongPress != null) setOnLongClickListener { onLongPress(); true }
        })
    }
    fun LinearLayout.options(choices: List<String>, current: Int, select: (Int) -> Unit) {
        add(row().apply {
            background = shape(soft, 15)
            pad(4)
            choices.forEachIndexed { index, choice ->
                add(label(choice, 14, if (index == current) accent else secondary, index == current).oneLine().apply {
                    if (index == current) background = shape(paper, 12)
                    gravity = Gravity.CENTER
                    minimumHeight = dp(40)
                    pad(4, 8)
                    isSelected = index == current
                    hit(12) { if (index != current) select(index) }
                }, 0, WRAP, 1f)
            }
        })
    }
    fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
