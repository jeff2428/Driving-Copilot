package tw.roadguard.aegis.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * UI-1：Apple Maps 設計語言色彩與元件樣式系統
 * 完整支援日間（透亮白毛玻璃）與夜間（深碳黑 #1C1C1E 毛玻璃）動態切換。
 */
internal object AppleMapTheme {

    data class Palette(
        val isDark: Boolean,
        val glassSurface: Int,
        val glassElevated: Int,
        val glassBorder: Int,
        val sheetBg: Int,
        val groupBg: Int,
        val fieldBg: Int,
        val separator: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val blue: Int,
        val red: Int,
        val amber: Int,
        val green: Int,
        val purple: Int,
        val teal: Int,
        val overspeedCardBg: Int,
        val progressTrack: Int
    )

    val Light = Palette(
        isDark = false,
        glassSurface = Color.parseColor("#EBFFFFFF"),
        glassElevated = Color.parseColor("#F5FFFFFF"),
        glassBorder = Color.parseColor("#24000000"),
        sheetBg = Color.parseColor("#F2F2F7"),
        groupBg = Color.parseColor("#FFFFFF"),
        fieldBg = Color.parseColor("#E5E5EA"),
        separator = Color.parseColor("#33000000"),
        textPrimary = Color.parseColor("#1C1C1E"),
        textSecondary = Color.parseColor("#6C6C70"),
        blue = Color.parseColor("#007AFF"),
        red = Color.parseColor("#FF3B30"),
        amber = Color.parseColor("#FF9500"),
        green = Color.parseColor("#34C759"),
        purple = Color.parseColor("#AF52DE"),
        teal = Color.parseColor("#007AFF"),
        overspeedCardBg = Color.parseColor("#F2FF3B30"),
        progressTrack = Color.parseColor("#1F000000")
    )

    val Dark = Palette(
        isDark = true,
        glassSurface = Color.parseColor("#EB1C1C1E"),
        glassElevated = Color.parseColor("#F22C2C2E"),
        glassBorder = Color.parseColor("#26FFFFFF"),
        sheetBg = Color.parseColor("#000000"),
        groupBg = Color.parseColor("#1C1C1E"),
        fieldBg = Color.parseColor("#2C2C2E"),
        separator = Color.parseColor("#FF38383A"),
        textPrimary = Color.parseColor("#FFFFFF"),
        textSecondary = Color.parseColor("#AEAEB2"),
        blue = Color.parseColor("#0A84FF"),
        red = Color.parseColor("#FF453A"),
        amber = Color.parseColor("#FF9F0A"),
        green = Color.parseColor("#30D158"),
        purple = Color.parseColor("#BF5AF2"),
        teal = Color.parseColor("#64D2FF"),
        overspeedCardBg = Color.parseColor("#F2FF453A"),
        progressTrack = Color.parseColor("#2EFFFFFF")
    )

    fun palette(isDark: Boolean): Palette = if (isDark) Dark else Light

    fun isSystemDark(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    fun resolveIsDark(context: Context, mapModePref: Int): Boolean = when (mapModePref) {
        1 -> false
        2 -> true
        else -> isSystemDark(context)
    }

    fun roundedRect(
        fillColor: Int,
        cornerPx: Float,
        strokeColor: Int? = null,
        strokePx: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerPx
        setColor(fillColor)
        if (strokeColor != null && strokePx > 0) {
            setStroke(strokePx, strokeColor)
        }
    }

    fun oval(
        fillColor: Int,
        strokeColor: Int? = null,
        strokePx: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fillColor)
        if (strokeColor != null && strokePx > 0) {
            setStroke(strokePx, strokeColor)
        }
    }
}
