package com.konix.lightbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable

/**
 * Icons drawn as bitmaps with Canvas paths — no font glyphs at all.
 * Achour's head unit lacks the emoji/symbol glyphs the buttons used before
 * (and its theme hid button text), so font-based "icons" rendered as blank
 * blocks. A drawn bitmap renders identically on every device.
 * v1.3.4 refinement: thinner strokes, glyphs optically recentered per icon
 * and scaled to ~84% of the canvas so they sit smaller and cleaner.
 */
object Icons {
    enum class Kind { BACK, FWD, RELOAD, DOWN, MENU, HOME, MAPS, MUSIC, VIDEO, RADIO, ARROW, PLUS, MIC, BOOKMARK, HISTORY, CODE, COPY, PASTE, ERASE, CLOSE, TAB_ADD, FOLDER_ADD, LEVEL_UP, SHARE }

    fun get(ctx: Context, kind: Kind, dp: Int = 24, raw: Boolean = false): BitmapDrawable {
        val density = ctx.resources.displayMetrics.density
        // v1.8.19: glyph sizes follow the user's interface size scale
        // (Tools > Interface size...); raw=true is for the simulator's
        // own preview, which passes pre-scaled values.
        val s = (dp * density * (if (raw) 1f else ctx.uiScale(false))).toInt().coerceAtLeast(24)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 0.052f * s
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val S = s.toFloat()
        // shrink every glyph toward the centre: smaller, with breathing room
        c.translate(S / 2, S / 2)
        c.scale(0.84f, 0.84f)
        c.translate(-S / 2, -S / 2)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            c.drawLine(x1 * S, y1 * S, x2 * S, y2 * S, stroke)
        fun tri(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            val path = Path()
            path.moveTo(x1 * S, y1 * S); path.lineTo(x2 * S, y2 * S); path.lineTo(x3 * S, y3 * S)
            path.close()
            c.drawPath(path, fill)
        }
        when (kind) {
            Kind.BACK -> { line(0.63f, 0.20f, 0.35f, 0.50f); line(0.35f, 0.50f, 0.63f, 0.80f) }
            Kind.FWD -> { line(0.37f, 0.20f, 0.65f, 0.50f); line(0.65f, 0.50f, 0.37f, 0.80f) }
            Kind.RELOAD -> {
                c.drawArc(RectF(0.26f * S, 0.26f * S, 0.78f * S, 0.78f * S), -80f, 300f, false, stroke)
                tri(0.71f, 0.19f, 0.45f, 0.17f, 0.57f, 0.36f)
            }
            Kind.DOWN -> {
                line(0.50f, 0.18f, 0.50f, 0.63f)
                line(0.50f, 0.63f, 0.32f, 0.45f); line(0.50f, 0.63f, 0.68f, 0.45f)
                line(0.25f, 0.68f, 0.25f, 0.83f); line(0.25f, 0.83f, 0.75f, 0.83f); line(0.75f, 0.83f, 0.75f, 0.68f)
            }
            Kind.MENU -> { line(0.28f, 0.33f, 0.72f, 0.33f); line(0.28f, 0.50f, 0.72f, 0.50f); line(0.28f, 0.67f, 0.72f, 0.67f) }
            Kind.ARROW -> {
                line(0.20f, 0.50f, 0.76f, 0.50f)
                line(0.76f, 0.50f, 0.55f, 0.30f); line(0.76f, 0.50f, 0.55f, 0.70f)
            }
            Kind.PLUS -> { line(0.50f, 0.28f, 0.50f, 0.72f); line(0.28f, 0.50f, 0.72f, 0.50f) }
            Kind.MIC -> {
                c.drawRoundRect(RectF(0.42f * S, 0.13f * S, 0.58f * S, 0.52f * S), 0.08f * S, 0.08f * S, stroke)
                c.drawArc(RectF(0.31f * S, 0.28f * S, 0.69f * S, 0.68f * S), 0f, 180f, false, stroke)
                line(0.50f, 0.68f, 0.50f, 0.82f)
                line(0.36f, 0.86f, 0.64f, 0.86f)
            }
            Kind.HOME -> {
                line(0.19f, 0.51f, 0.50f, 0.23f); line(0.50f, 0.23f, 0.81f, 0.51f)
                line(0.30f, 0.43f, 0.30f, 0.77f); line(0.30f, 0.77f, 0.70f, 0.77f); line(0.70f, 0.77f, 0.70f, 0.43f)
                line(0.45f, 0.77f, 0.45f, 0.59f); line(0.45f, 0.59f, 0.55f, 0.59f); line(0.55f, 0.59f, 0.55f, 0.77f)
            }
            Kind.MAPS -> {
                c.drawCircle(0.50f * S, 0.37f * S, 0.17f * S, stroke)
                c.drawCircle(0.50f * S, 0.37f * S, 0.06f * S, fill)
                line(0.375f, 0.48f, 0.50f, 0.82f); line(0.625f, 0.48f, 0.50f, 0.82f)
            }
            Kind.MUSIC -> {
                val beam = Path()
                beam.moveTo(0.36f * S, 0.34f * S); beam.lineTo(0.72f * S, 0.28f * S)
                beam.lineTo(0.72f * S, 0.38f * S); beam.lineTo(0.36f * S, 0.44f * S); beam.close()
                c.drawPath(beam, fill)
                line(0.36f, 0.39f, 0.36f, 0.70f); line(0.72f, 0.33f, 0.72f, 0.64f)
                c.drawOval(RectF(0.235f * S, 0.635f * S, 0.395f * S, 0.775f * S), fill)
                c.drawOval(RectF(0.595f * S, 0.575f * S, 0.755f * S, 0.715f * S), fill)
            }
            Kind.VIDEO -> {
                c.drawRoundRect(RectF(0.17f * S, 0.29f * S, 0.83f * S, 0.71f * S), 0.08f * S, 0.08f * S, stroke)
                tri(0.43f, 0.40f, 0.43f, 0.60f, 0.65f, 0.50f)
            }
            Kind.COPY -> {
                // two overlapping sheets
                c.drawRoundRect(RectF(0.36f * S, 0.20f * S, 0.78f * S, 0.62f * S), 0.07f * S, 0.07f * S, stroke)
                c.drawRoundRect(RectF(0.22f * S, 0.38f * S, 0.64f * S, 0.80f * S), 0.07f * S, 0.07f * S, stroke)
            }
            Kind.PASTE -> {
                // clipboard with clip tab and two text lines
                c.drawRoundRect(RectF(0.26f * S, 0.24f * S, 0.74f * S, 0.82f * S), 0.06f * S, 0.06f * S, stroke)
                c.drawRoundRect(RectF(0.40f * S, 0.14f * S, 0.60f * S, 0.30f * S), 0.05f * S, 0.05f * S, fill)
                line(0.37f, 0.48f, 0.63f, 0.48f)
                line(0.37f, 0.63f, 0.58f, 0.63f)
            }
            Kind.ERASE -> {
                // backspace outline: pointed left end, X inside
                val bp = Path()
                bp.moveTo(0.32f * S, 0.27f * S); bp.lineTo(0.80f * S, 0.27f * S)
                bp.lineTo(0.80f * S, 0.73f * S); bp.lineTo(0.32f * S, 0.73f * S)
                bp.lineTo(0.18f * S, 0.50f * S); bp.close()
                c.drawPath(bp, stroke)
                line(0.50f, 0.40f, 0.66f, 0.60f); line(0.66f, 0.40f, 0.50f, 0.60f)
            }
            Kind.CLOSE -> {
                line(0.30f, 0.30f, 0.70f, 0.70f); line(0.70f, 0.30f, 0.30f, 0.70f)
            }
            Kind.TAB_ADD -> {
                // window outline with a plus — "add tab"
                c.drawRoundRect(RectF(0.18f * S, 0.26f * S, 0.82f * S, 0.76f * S), 0.07f * S, 0.07f * S, stroke)
                line(0.50f, 0.40f, 0.50f, 0.62f); line(0.39f, 0.51f, 0.61f, 0.51f)
            }
            Kind.FOLDER_ADD -> {
                // folder outline with a plus — "create group"
                val fp = Path()
                fp.moveTo(0.16f * S, 0.76f * S); fp.lineTo(0.16f * S, 0.30f * S)
                fp.lineTo(0.42f * S, 0.30f * S); fp.lineTo(0.52f * S, 0.40f * S)
                fp.lineTo(0.84f * S, 0.40f * S); fp.lineTo(0.84f * S, 0.76f * S)
                fp.close()
                c.drawPath(fp, stroke)
                line(0.50f, 0.53f, 0.50f, 0.67f); line(0.43f, 0.60f, 0.57f, 0.60f)
            }
            Kind.LEVEL_UP -> {
                // arrow rising into a tray — "close group / go to parent"
                line(0.50f, 0.64f, 0.50f, 0.30f)
                line(0.33f, 0.45f, 0.50f, 0.28f); line(0.67f, 0.45f, 0.50f, 0.28f)
                line(0.24f, 0.80f, 0.76f, 0.80f)
                line(0.24f, 0.80f, 0.24f, 0.68f); line(0.76f, 0.80f, 0.76f, 0.68f)
            }
            Kind.BOOKMARK -> {
                // ribbon bookmark: outline with the notch at the bottom
                line(0.33f, 0.20f, 0.67f, 0.20f); line(0.67f, 0.20f, 0.67f, 0.80f)
                line(0.67f, 0.80f, 0.50f, 0.63f); line(0.50f, 0.63f, 0.33f, 0.80f)
                line(0.33f, 0.80f, 0.33f, 0.20f)
            }
            Kind.HISTORY -> {
                // clock face with two hands
                c.drawCircle(0.50f * S, 0.50f * S, 0.31f * S, stroke)
                line(0.50f, 0.50f, 0.50f, 0.31f)
                line(0.50f, 0.50f, 0.65f, 0.58f)
            }
            Kind.SHARE -> {
                // three nodes joined by two struts — the share glyph
                line(0.35f, 0.46f, 0.65f, 0.28f)
                line(0.35f, 0.54f, 0.65f, 0.72f)
                c.drawCircle(0.28f * S, 0.50f * S, 0.095f * S, fill)
                c.drawCircle(0.72f * S, 0.23f * S, 0.095f * S, fill)
                c.drawCircle(0.72f * S, 0.77f * S, 0.095f * S, fill)
            }
            Kind.CODE -> {
                // </> brackets with a slash
                line(0.38f, 0.32f, 0.24f, 0.50f); line(0.24f, 0.50f, 0.38f, 0.68f)
                line(0.62f, 0.32f, 0.76f, 0.50f); line(0.76f, 0.50f, 0.62f, 0.68f)
                line(0.56f, 0.28f, 0.44f, 0.72f)
            }
            Kind.RADIO -> {
                line(0.52f, 0.51f, 0.78f, 0.22f)
                c.drawCircle(0.50f * S, 0.56f * S, 0.06f * S, fill)
                for (r in floatArrayOf(0.16f, 0.27f)) {
                    val box = RectF((0.50f - r) * S, (0.56f - r) * S, (0.50f + r) * S, (0.56f + r) * S)
                    c.drawArc(box, -50f, 100f, false, stroke)
                    c.drawArc(box, 130f, 100f, false, stroke)
                }
            }
        }
        return BitmapDrawable(ctx.resources, bmp)
    }
}
