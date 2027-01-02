package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Jednotný vzhled: tmavé plochy, zaoblené rohy, žlutá jako zvýraznění, ikony místo emoji. */
object Ui {
    val ACCENT = 0xFFFFD54F.toInt()
    val SURFACE = 0xFF1C1C1E.toInt()
    val SURFACE2 = 0xFF2A2A2D.toInt()
    val TEXT2 = 0xB3FFFFFF.toInt()
    val GREEN = 0xFF2E7D32.toInt()

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    /** Zaoblený obdélník dané barvy. */
    fun round(ctx: Context, color: Int, radiusDp: Int, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(ctx, 1), strokeColor)
        }

    fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** Ikona v dané barvě a velikosti. */
    fun icon(ctx: Context, res: Int, color: Int = Color.WHITE, sizeDp: Int = 22): Drawable {
        val d = ContextCompat.getDrawable(ctx, res)!!.mutate()
        d.setTint(color)
        val s = dp(ctx, sizeDp)
        d.setBounds(0, 0, s, s)
        return d
    }

    /** Znaky v textu → stejné ikony jako na tlačítkách (jedna funkce = všude stejná ikona). */
    private val INLINE = mapOf(
        "✋" to R.drawable.ic_hand, "☁" to R.drawable.ic_cloud, "⚡" to R.drawable.ic_flash,
        "⏱" to R.drawable.ic_timer, "🔦" to R.drawable.ic_torch, "🎨" to R.drawable.ic_filter
    )

    fun inline(tv: TextView, text: String): CharSequence {
        if (INLINE.keys.none { it in text }) return text
        val out = android.text.SpannableString(text)
        val size = (tv.textSize * 1.2f).toInt()
        val align = if (android.os.Build.VERSION.SDK_INT >= 29) android.text.style.DynamicDrawableSpan.ALIGN_CENTER
        else android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM
        for ((sign, res) in INLINE) {
            var i = text.indexOf(sign)
            while (i >= 0) {
                val d = icon(tv.context, res, tv.currentTextColor).apply { setBounds(0, 0, size, size) }
                out.setSpan(android.text.style.ImageSpan(d, align), i, i + sign.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i = text.indexOf(sign, i + sign.length)
            }
        }
        return out
    }

    /** Kulaté tlačítko s ikonou uprostřed (žlutá ikona = zapnuto). */
    fun circleIcon(ctx: Context, res: Int, on: Boolean, sizeDp: Int = 42, bg: Int = 0xE62C2C2C.toInt()): Drawable {
        val ic = icon(ctx, res, if (on) ACCENT else Color.WHITE)
        val ld = LayerDrawable(arrayOf(circle(bg), ic))
        val s = dp(ctx, sizeDp)
        val i = (s - dp(ctx, 22)) / 2
        ld.setLayerInset(1, i, i, i, i)
        ld.setBounds(0, 0, s, s)
        return ld
    }

    /** Tlačítko v liště ⠿: ikona a případně hodnota; žlutá = zapnuto. Popis se ukáže po podržení. */
    fun quick(tv: TextView, res: Int?, value: String, desc: String, on: Boolean) {
        val c = if (on) ACCENT else Color.WHITE
        tv.setCompoundDrawablesRelative(res?.let { icon(tv.context, it, c, 24) }, null, null, null)
        tv.compoundDrawablePadding = if (res != null && value.isNotEmpty()) dp(tv.context, 3) else 0
        tv.text = value
        tv.setTextColor(c)
        tv.contentDescription = desc
        tv.tooltipText = desc
    }

    /** Tlačítko lišty: ikona nad popiskem. */
    fun barButton(tv: TextView, res: Int, label: String, color: Int = Color.WHITE) {
        tv.setCompoundDrawables(null, icon(tv.context, res, color), null, null)
        tv.compoundDrawablePadding = dp(tv.context, 4)
        tv.text = label
        tv.setTextColor(if (color == Color.WHITE) TEXT2 else color)
        tv.textSize = 12f
        tv.gravity = Gravity.CENTER
    }

    /** Ikona vlevo od textu (štítky nahoře). */
    fun startIcon(tv: TextView, res: Int, color: Int = Color.WHITE, sizeDp: Int = 18) {
        tv.setCompoundDrawablesRelative(icon(tv.context, res, color, sizeDp), null, null, null)
    }

    /** Zaoblené rohy obsahu (miniatury). */
    fun clipRound(v: View, radiusDp: Int) {
        val r = dp(v.context, radiusDp).toFloat()
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, o: Outline) = o.setRoundRect(0, 0, view.width, view.height, r)
        }
        v.clipToOutline = true
    }

    /** Hlavní tlačítko okna: plné žluté se zaoblením. */
    fun filled(tv: TextView) {
        tv.background = round(tv.context, ACCENT, 22)
        tv.setTextColor(Color.BLACK)
        tv.setPadding(dp(tv.context, 18), 0, dp(tv.context, 18), 0)
    }

    /** Karta nastavení: ikona ve žlutém čtverečku, nadpis, souhrn a vpravo šipka nebo přepínač. */
    fun card(ctx: Context, res: Int, title: String, end: View?): Pair<LinearLayout, TextView> {
        val sum = TextView(ctx).apply { textSize = 12.5f; setTextColor(TEXT2) }
        val iconBox = TextView(ctx).apply {
            background = round(ctx, 0x26FFD54F, 12)
            gravity = Gravity.CENTER
            setCompoundDrawables(icon(ctx, res, ACCENT), null, null, null)
            setPadding(dp(ctx, 8), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 38), dp(ctx, 38))
        }
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 14), 0, dp(ctx, 8), 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(ctx).apply {
                text = title; textSize = 16f; setTextColor(Color.WHITE)
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            addView(sum)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = round(ctx, SURFACE2, 18)
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(ctx, 9) }
            addView(iconBox)
            addView(texts)
            addView(end ?: TextView(ctx).apply { text = "›"; textSize = 22f; setTextColor(TEXT2) })
        }
        return row to sum
    }

    /** Nadpis skupiny v nastavení (žlutý, malé písmo). */
    fun section(ctx: Context, t: String) = TextView(ctx).apply {
        text = t.uppercase()
        textSize = 12f
        letterSpacing = 0.08f
        setTextColor(ACCENT)
        setTypeface(null, android.graphics.Typeface.BOLD)
        setPadding(dp(ctx, 4), dp(ctx, 16), 0, dp(ctx, 4))
    }
}
