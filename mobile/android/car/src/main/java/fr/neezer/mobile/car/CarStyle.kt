package fr.neezer.mobile.car

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.designsystem.NzColors
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzMix

/**
 * The car's palette and the few Android factories every car view shares.
 *
 * The colours are the APP's: the theme and the accent chosen in Réglages
 * (`ui.theme`, `ui.accent`, Pochette's sleeve), resolved by the design system's
 * own `Sillon.theme` — the car used to paint Encre and its lemon whatever the
 * app wore (reported: the car mode must follow the app's theme). [refresh]
 * reads them again; the overlay calls it each time it is built, so a theme
 * changed in the app is the car's at its next opening.
 */
object CarStyle {
    @Volatile
    private var palette: NzColors = Sillon.theme(NzThemeKind.Encre, null, null)

    /** Reads the app's theme from the core's settings (disk only, no request). */
    fun refresh() {
        val settings = runCatching { NzBridge.core?.settings()?.settings() }.getOrNull() ?: return
        val kind = when (settings.theme) {
            "papier" -> NzThemeKind.Papier
            "pochette" -> NzThemeKind.Pochette
            else -> NzThemeKind.Encre
        }
        palette = Sillon.theme(kind, settings.accent?.let(::colourOf), settings.coverAccent?.let(::colourOf))
    }

    val BG: Int get() = palette.bg.toArgb()
    val S1: Int get() = palette.s1.toArgb()
    val S2: Int get() = palette.s2.toArgb()
    val LN: Int get() = palette.ln.toArgb()
    val TX: Int get() = palette.tx.toArgb()
    val DIM: Int get() = palette.dim.toArgb()

    /** Secondary text, one step above [DIM]: placeholders and subtitles. */
    val SUB: Int get() = nzMix(palette.tx, palette.dim, 0.55f).toArgb()
    val AC: Int get() = palette.ac.toArgb()
    val ONAC: Int get() = palette.onac.toArgb()

    /** The text colour at [alpha] (0–255): hairlines, washes, dashed outlines. */
    fun ink(alpha: Int): Int = Color.argb(alpha, Color.red(TX), Color.green(TX), Color.blue(TX))

    /** The ground at [alpha]: the overlay card's glass. */
    fun ground(alpha: Int): Int = Color.argb(alpha, Color.red(BG), Color.green(BG), Color.blue(BG))

    /** The accent at [alpha]: a pinned control's wash. */
    fun accent(alpha: Int): Int = Color.argb(alpha, Color.red(AC), Color.green(AC), Color.blue(AC))

    /** An alert stays an alert in every theme. */
    val WARN: Int = Color.parseColor("#FF8A65")

    /** Whether the ground is dark (the status icons' colour). */
    val dark: Boolean get() = palette.isDark

    /** `#RRGGBB` as a colour (the only shape the store accepts). */
    private fun colourOf(hex: String): androidx.compose.ui.graphics.Color? {
        val digits = hex.trim().removePrefix("#")
        if (digits.length != 6) return null
        val value = digits.toLongOrNull(16) ?: return null
        return androidx.compose.ui.graphics.Color(0xFF000000 or value)
    }

    fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    fun sp(value: Float): Float = value

    fun roundRect(context: Context, fill: Int, stroke: Int = Color.TRANSPARENT, radiusDp: Float = 20f, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(context, strokeDp), stroke)
        }

    fun pill(context: Context, fill: Int, stroke: Int = Color.TRANSPARENT): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(context, 1f), stroke)
        }

    fun text(context: Context, value: String, size: Float, color: Int = TX, display: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = if (display) CarType.display(context) else CarType.body(context)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }

    fun monoText(context: Context, value: String, size: Float, color: Int = DIM): TextView =
        TextView(context).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = CarType.mono(context)
            includeFontPadding = false
        }
}
