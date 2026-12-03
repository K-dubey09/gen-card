package com.gencard.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/**
 * Renders a JSON "card spec" to a bitmap — the on-device twin of the web
 * app's card themes (same palette names as src/lib/config.ts in the GenCard
 * web repo). Fully offline canvas rendering, no WebView involved.
 *
 * Example spec (every key is optional — sensible defaults everywhere):
 * ```json
 * {
 *   "theme": "teal",
 *   "width": 1080, "height": 1350, "radius": 40,
 *   "background": {"type": "linear", "colors": ["#0d9488", "#134e4a"]},
 *   "accent": "#2dd4bf", "logo": "GC",
 *   "title": "Membership Card", "subtitle": "GenCard",
 *   "body": ["Holder: Jane Doe", "ID: GC-0007", "Valid: 2026–2027"],
 *   "footer": "Issued by GenCard",
 *   "titleColor": "#ffffff", "textColor": "#ccfbf1",
 *   "titleSize": 96, "subtitleSize": 48, "bodySize": 40, "footerSize": 32,
 *   "padding": 96
 * }
 * ```
 */
object CardSpec {

    data class Palette(
        val bgStart: String,
        val bgEnd: String,
        val accent: String,
        val title: String,
        val text: String
    )

    /** Same theme names as the GenCard web app. */
    val THEMES: Map<String, Palette> = mapOf(
        "teal" to Palette("#0d9488", "#134e4a", "#2dd4bf", "#ffffff", "#ccfbf1"),
        "cyan" to Palette("#0891b2", "#164e63", "#22d3ee", "#ffffff", "#cffafe"),
        "amber" to Palette("#d97706", "#78350f", "#fbbf24", "#ffffff", "#fef3c7"),
        "rose" to Palette("#e11d48", "#881337", "#fb7185", "#ffffff", "#ffe4e6"),
        "violet" to Palette("#7c3aed", "#4c1d95", "#a78bfa", "#ffffff", "#ede9fe"),
        "orange" to Palette("#ea580c", "#7c2d12", "#fb923c", "#ffffff", "#ffedd5"),
        "lime" to Palette("#65a30d", "#365314", "#a3e635", "#ffffff", "#ecfccb"),
        "slate" to Palette("#334155", "#0f172a", "#94a3b8", "#ffffff", "#e2e8f0")
    )

    fun render(spec: JSONObject, overrideWidth: Int = -1, overrideHeight: Int = -1): Bitmap {
        val palette = THEMES[spec.optString("theme", "teal").lowercase()] ?: THEMES.getValue("teal")

        val w = (if (overrideWidth > 0) overrideWidth else spec.optInt("width", 1080))
            .coerceIn(320, 4096)
        val h = (if (overrideHeight > 0) overrideHeight else spec.optInt("height", 1350))
            .coerceIn(320, 4096)
        val pad = spec.optInt("padding", (w * 0.08).toInt()).coerceAtLeast(24)
        val radius = spec.optInt("radius", 40).toFloat()
        val accent = parseColor(spec.optString("accent", palette.accent), palette.accent)
        val titleColor = parseColor(spec.optString("titleColor", palette.title), palette.title)
        val textColor = parseColor(spec.optString("textColor", palette.text), palette.text)

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        // ── Background ────────────────────────────────────────────────────
        val bg = spec.optJSONObject("background")
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        when {
            bg != null && bg.optString("type") == "linear" -> {
                val colors = bg.optJSONArray("colors")
                    ?: jsonArrayOf(palette.bgStart, palette.bgEnd)
                val cols = IntArray(max(1, colors.length()))
                for (i in 0 until colors.length()) {
                    cols[i] = parseColor(colors.optString(i, palette.bgStart), palette.bgStart)
                }
                bgPaint.shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    cols.first(), cols.last(), Shader.TileMode.CLAMP
                )
            }
            bg != null && bg.optString("type") == "radial" -> {
                val colors = bg.optJSONArray("colors")
                    ?: jsonArrayOf(palette.bgStart, palette.bgEnd)
                val cols = IntArray(max(1, colors.length()))
                for (i in 0 until colors.length()) {
                    cols[i] = parseColor(colors.optString(i, palette.bgStart), palette.bgStart)
                }
                bgPaint.shader = RadialGradient(
                    w / 2f, h * 0.42f, max(w, h) * 0.85f,
                    cols.first(), cols.last(), Shader.TileMode.CLAMP
                )
            }
            bg != null && bg.has("color") ->
                bgPaint.color = parseColor(bg.optString("color", palette.bgStart), palette.bgStart)
            else -> bgPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                parseColor(palette.bgStart, palette.bgStart),
                parseColor(palette.bgEnd, palette.bgEnd),
                Shader.TileMode.CLAMP
            )
        }
        // Rounded-rect card background (radius 0 → full-bleed rectangle).
        // PNG export keeps the corners transparent; PDF export composites on white.
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, bgPaint)

        // ── Monogram badge ────────────────────────────────────────────────
        val logo = spec.optString("logo", "").trim()
        if (logo.isNotEmpty()) {
            val r = w * 0.06f
            val cx = w - pad - r
            val cy = pad + r
            val cp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
            c.drawCircle(cx, cy, r, cp)
            val lp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.DEFAULT_BOLD
                color = Color.WHITE
                textSize = r * 0.95f
                textAlign = Paint.Align.CENTER
            }
            c.drawText(
                logo.take(3),
                cx,
                cy - (lp.descent() + lp.ascent()) / 2f,
                lp
            )
        }

        var y = pad.toFloat()
        if (logo.isNotEmpty()) y += w * 0.02f

        val maxWidth = w - pad * 2

        // ── Title (auto-shrinks to fit 45% of the card height) ────────────
        val title = spec.optString("title", "").trim()
        if (title.isNotEmpty()) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.DEFAULT_BOLD
                color = titleColor
            }
            val startSize = spec.optInt("titleSize", w / 11).toFloat().coerceAtLeast(18f)
            val layout = fitLayout(title, tp, maxWidth, (h * 0.45f).toInt(), startSize)
            c.save()
            c.translate(pad.toFloat(), y)
            layout.draw(c)
            c.restore()
            y += layout.height + startSize * 0.35f
            // Accent underline
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
            c.drawRect(
                pad.toFloat(), y, pad + min(w * 0.30f, maxWidth.toFloat() * 0.6f), y + 10f,
                linePaint
            )
            y += 34f
        }

        // ── Subtitle ──────────────────────────────────────────────────────
        val subtitle = spec.optString("subtitle", "").trim()
        if (subtitle.isNotEmpty()) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                color = accent
            }
            val layout = fitLayout(
                subtitle, tp, maxWidth, (h * 0.2f).toInt(),
                spec.optInt("subtitleSize", w / 22).toFloat().coerceAtLeast(16f)
            )
            c.save()
            c.translate(pad.toFloat(), y)
            layout.draw(c)
            c.restore()
            y += layout.height + 28f
        }

        // ── Body lines ────────────────────────────────────────────────────
        val body = spec.optJSONArray("body")
        if (body != null && body.length() > 0) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                color = textColor
            }
            tp.textSize = spec.optInt("bodySize", w / 26).toFloat().coerceAtLeast(14f)
            for (i in 0 until body.length()) {
                val line = body.optString(i, "").trim()
                if (line.isEmpty()) { y += tp.textSize * 0.6f; continue }
                val layout = layoutOf(line, tp, maxWidth)
                c.save()
                c.translate(pad.toFloat(), y)
                layout.draw(c)
                c.restore()
                y += layout.height + tp.textSize * 0.45f
            }
        }

        // ── Footer (bottom aligned) ───────────────────────────────────────
        val footer = spec.optString("footer", "").trim()
        if (footer.isNotEmpty()) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                color = textColor
                alpha = 210
            }
            val layout = layoutOf(
                footer, tp, maxWidth,
                spec.optInt("footerSize", w / 30).toFloat().coerceAtLeast(12f)
            )
            c.save()
            c.translate(pad.toFloat(), (h - pad - layout.height).toFloat())
            layout.draw(c)
            c.restore()
        }

        return bmp
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun jsonArrayOf(vararg s: String): JSONArray = JSONArray().apply { s.forEach { put(it) } }

    private fun parseColor(hex: String, fallback: String): Int = try {
        Color.parseColor(hex.trim())
    } catch (_: Exception) {
        Color.parseColor(fallback)
    }

    private fun layoutOf(text: String, tp: TextPaint, width: Int, size: Float? = null): StaticLayout {
        if (size != null) tp.textSize = size
        return StaticLayout.Builder
            .obtain(text, 0, text.length, tp, width.coerceAtLeast(50))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.15f)
            .setIncludePad(false)
            .build()
    }

    /** Shrinks the font until the text fits [maxHeight] (or reaches 18 px). */
    private fun fitLayout(text: String, tp: TextPaint, width: Int, maxHeight: Int, startSize: Float): StaticLayout {
        var size = startSize
        while (true) {
            tp.textSize = size
            val l = layoutOf(text, tp, width)
            if (l.height <= maxHeight || size <= 18f) return l
            size *= 0.9f
        }
    }
}
