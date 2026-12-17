package com.storytv.settings

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.widget.TextView

/** Shared palette and view helpers for the settings screen. */
internal object SettingsTheme {
    val BG = Color.parseColor("#0E0F13")
    val SURFACE = Color.parseColor("#171A20")
    val SURFACE_HI = Color.parseColor("#242833")
    val STROKE = Color.parseColor("#2A2F38")
    val TEXT = Color.parseColor("#F4F6F9")
    val SUBTLE = Color.parseColor("#9AA1AD")
    val FAINT = Color.parseColor("#6B7280")
    val ACCENT = Color.parseColor("#4F8BFF")
    val ACCENT_HI = Color.parseColor("#6FA0FF")
    val ACCENT_DIM = (0x40 shl 24) or (ACCENT and 0x00FFFFFF)
    val PRESS = Color.parseColor("#33FFFFFF")
    val DANGER = Color.parseColor("#E57373")
}

internal fun Context.dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

internal fun Context.text(s: String, size: Float, color: Int, bold: Boolean = false) =
    TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

internal fun Context.shape(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

internal fun states(focused: Drawable, pressed: Drawable?, normal: Drawable) = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_focused), focused)
    pressed?.let { addState(intArrayOf(android.R.attr.state_pressed), it) }
    addState(intArrayOf(), normal)
}

internal fun Context.ghost(radius: Int = 12): Drawable = states(
    shape(SettingsTheme.PRESS, radius, 2, Color.WHITE),
    shape(SettingsTheme.PRESS, radius),
    shape(Color.TRANSPARENT, radius),
)

internal fun Context.buttonBg(radius: Int = 12): Drawable = states(
    shape(SettingsTheme.SURFACE_HI, radius, 2, Color.WHITE),
    shape(SettingsTheme.SURFACE_HI, radius),
    shape(SettingsTheme.SURFACE, radius, 1, SettingsTheme.STROKE),
)
