package com.rexy.knowme.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal const val FULL = LayoutParams.MATCH_PARENT
internal const val FIT = LayoutParams.WRAP_CONTENT
internal val ink = Color.rgb(21, 43, 46)
internal val subtle = Color.rgb(80, 102, 110)
internal val jade = Color.rgb(0, 112, 90)
internal val mint = Color.rgb(221, 246, 237)
internal val amber = Color.rgb(147, 76, 15)
internal val errorInk = Color.rgb(168, 48, 47)
internal val fog = Color.rgb(241, 246, 246)

internal fun Context.dp(size: Int) = (resources.displayMetrics.density * size).roundToInt()

internal fun Context.surface(fill: Int, radius: Int = 16, end: Int = fill, border: Int = Color.TRANSPARENT) =
    GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(fill, end)).apply {
        cornerRadius = dp(radius).toFloat()
        if (border != Color.TRANSPARENT) setStroke(dp(1), border)
    }

internal fun Context.panel(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(18), dp(18), dp(18), dp(18))
    background = surface(0xFAFFFFFF.toInt(), 24, 0xF5FFFFFF.toInt(), Color.WHITE)
    elevation = dp(1).toFloat()
}

internal fun Context.row() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    isBaselineAligned = false
}

internal fun LinearLayout.put(child: View, top: Int = 0, height: Int = FIT, width: Int = FULL,
                             weight: Float = 0f, gap: Int = 0) {
    addView(child, LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = context.dp(top)
        marginStart = context.dp(gap)
    })
}

internal fun Context.label(value: String, size: Int = 14, color: Int = ink, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setLineSpacing(0f, 1.08f)
        if (bold && size >= 18) setTypeface(typeface, Typeface.BOLD)
    }

internal fun Context.action(value: String, block: () -> Unit) = Button(this).apply {
    isAllCaps = false
    textSize = 15f
    text = value
    minWidth = 0
    minimumWidth = 0
    minHeight = dp(48)
    minimumHeight = dp(48)
    stateListAnimator = null
    elevation = 0f
    setPadding(dp(8), dp(6), dp(8), dp(6))
    tone(mint, jade)
    setOnClickListener { block() }
}

internal fun TextView.tone(fill: Int, fg: Int, radius: Int = 16) {
    val hit = context.surface(Color.WHITE, radius)
    background = RippleDrawable(ColorStateList.valueOf(0x22007765), context.surface(fill, radius), hit)
    setTextColor(fg)
}

internal fun formatUsage(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1000
    if (ms in 1 until 60_000L) return "$seconds 秒"
    // Keep the Windows fmtDurMs thresholds and round only after combining the raw intervals.
    val minutes = (seconds + 30) / 60
    return if (minutes < 60) "$minutes 分钟" else "${minutes/60} 小时 ${minutes%60} 分钟"
}
