package com.konix.lightbrowser

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The KoniX Orbit wheel, ported to the browser (v1.8.28) as an
 * on-demand plug-in: this view is only constructed when the wheel is
 * opened (tap the handle), so it costs nothing at startup.
 *
 * Adapted from KoniX-Orbit's WheelView by Achour's pick: same 5-slice
 * geometry, same curved sector labels (his virtual-circle spec, kept
 * verbatim), same gold/navy centre. What changed for the browser:
 * Orbit's built-in app icons, logo bitmaps and the Material icon font
 * are gone — slices take plain bitmaps, which MainActivity supplies
 * from the browser's own Canvas-drawn Icons (the head unit's font
 * lacks the glyphs anyway).
 */
class KxWheelView(
    context: Context,
    private val cx: Float,
    private val cy: Float,
    private val radius: Float,
    private val style: Int, // 0 bright+text, 1 glass+text, 2 bright icons, 3 glass icons
    private val labels: Array<String>,
    private val icons: Array<Bitmap?>,
    private val centerIcon: Bitmap?
) : View(context) {

    interface Listener {
        fun onSliceTap(slice: Int)
        fun onSliceLongPress(slice: Int)
        fun onCenterTap()
        fun onCenterLongPress()
        fun onOutsideTap()
    }

    var listener: Listener? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handler = Handler(Looper.getMainLooper())
    private var downHit = HIT_OUTSIDE
    private var longFired = false
    private val longRunnable = Runnable {
        if (downHit >= 0) {
            longFired = true
            listener?.onSliceLongPress(downHit)
        }
    }
    private val centerLongRunnable = Runnable {
        if (downHit == HIT_CENTER) {
            longFired = true
            listener?.onCenterLongPress()
        }
    }

    // Open animation: the wheel grows from the button (0.55R -> 1R) and fades in.
    private var animProgress = 0f

    init {
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                animProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun sliceColor(i: Int): Int {
        val base = BRIGHT[i]
        return if (style == 1 || style == 3) {
            // dark glass: same hue, dark + translucent
            Color.argb(185, Color.red(base) / 3, Color.green(base) / 3, Color.blue(base) / 3)
        } else base
    }

    private fun showText(): Boolean = style == 0 || style == 1

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = radius * (0.55f + 0.45f * animProgress)
        val inner = r * 0.36f
        val outer = RectF(cx - r, cy - r, cx + r, cy + r)

        // slices: slice i centered at -90 + 72*i degrees (0 = top, clockwise)
        for (i in 0 until 5) {
            val start = -90f - 36f + 72f * i
            paint.style = Paint.Style.FILL
            paint.color = sliceColor(i)
            canvas.drawArc(outer, start, 71f, true, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = 0xCCFFFFFF.toInt()
            canvas.drawArc(outer, start, 71f, true, paint)
        }
        // inner hole (logo navy)
        paint.style = Paint.Style.FILL
        paint.color = NAVY
        canvas.drawCircle(cx, cy, inner, paint)

        // icons (+ labels)
        for (i in 0 until 5) {
            val ang = Math.toRadians((-90 + 72 * i).toDouble())
            val iconR = if (showText()) r * 0.57f else r * 0.68f
            val ix = cx + cos(ang).toFloat() * iconR
            val iy = cy + sin(ang).toFloat() * iconR
            drawSliceIcon(canvas, i, ix, iy, r * 0.16f)
            if (showText() && labels[i].isNotEmpty()) {
                // Sector for slice i: exactly the drawn wedge (see the
                // Orbit original for the full reasoning).
                drawCurvedSectorText(
                    canvas, labels[i],
                    t1 = -126f + 72f * i, t2 = -55f + 72f * i,
                    outerR = r
                )
            }
        }

        // centre: gold ring + the level's icon
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * 0.035f
        paint.color = GOLD
        canvas.drawCircle(cx, cy, inner - paint.strokeWidth / 2f, paint)
        centerIcon?.let {
            val lr = inner * 0.52f
            val dst = RectF(cx - lr, cy - lr, cx + lr, cy + lr)
            paint.style = Paint.Style.FILL
            canvas.drawBitmap(it, null, dst, paint)
        }
    }

    /**
     * Centered curved text inside a circular sector — Achour's spec
     * from KoniX-Orbit, kept verbatim (virtual circle approach):
     * R_virtual = max(minRadius, R_outer - P - M/2); text wider than
     * the sector's arc budget is trimmed with a trailing "…" and
     * shifted radially inward, then re-verified; centring is by
     * explicit measurement (Align.LEFT + hOffset = (arcLength -
     * textWidth)/2) because drawTextOnPath's CENTER is inconsistent
     * across Android versions; bottom-half sectors use a reversed arc
     * sweep so the text stays upright.
     */
    private fun drawCurvedSectorText(
        canvas: Canvas,
        text: String,
        t1: Float,
        t2: Float,
        outerR: Float
    ) {
        val m = outerR * 0.072f                      // M: base font size
        val p = outerR * 0.03f                       // P: inset from the rim
        val minRadius = outerR * 0.80f               // never reach the icons
        val radialInwardShift = outerR * 0.08f
        val sideMargin = outerR * 0.04f
        val sweepRad = Math.toRadians((t2 - t1).toDouble()).toFloat()

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = m
        paint.isFakeBoldText = true
        val fm = paint.fontMetrics
        val textHalf = (fm.descent - fm.ascent) / 2f // ~ M/2

        val rVirtual = max(minRadius, outerR - p - textHalf)
        fun budget(radius: Float) = radius * sweepRad - sideMargin

        var display = text
        var rActive = rVirtual
        if (paint.measureText(text) > budget(rVirtual)) {
            // Trim + shift radially inward, then trim to the new budget.
            rActive = (rVirtual - radialInwardShift).coerceIn(minRadius, rVirtual)
            val b = budget(rActive)
            var candidate = text
            while (candidate.length > 1 &&
                paint.measureText(candidate + "…") > b
            ) {
                candidate = candidate.dropLast(1)
            }
            display = candidate + "…"
        }

        val rect = RectF(cx - rActive, cy - rActive, cx + rActive, cy + rActive)
        val mid = ((t1 + t2) / 2f % 360f + 360f) % 360f
        val bottomHalf = mid > 0f && mid < 180f
        val arcPath = Path()
        if (bottomHalf) {
            arcPath.addArc(rect, t2, -(t2 - t1))
        } else {
            arcPath.addArc(rect, t1, t2 - t1)
        }
        val arcLength = android.graphics.PathMeasure(arcPath, false).length

        paint.textAlign = Paint.Align.LEFT
        val hOffset = max(0f, (arcLength - paint.measureText(display)) / 2f)
        canvas.drawTextOnPath(
            display, arcPath, hOffset,
            -(fm.ascent + fm.descent) / 2f, paint
        )
        paint.isFakeBoldText = false
    }

    private fun drawSliceIcon(canvas: Canvas, index: Int, x: Float, y: Float, s: Float) {
        val bmp = icons.getOrNull(index)
        if (bmp != null) {
            canvas.save()
            val clip = Path()
            clip.addCircle(x, y, s * 0.98f, Path.Direction.CW)
            canvas.clipPath(clip)
            canvas.drawBitmap(bmp, null, RectF(x - s, y - s, x + s, y + s), paint)
            canvas.restore()
        } else { // empty slot: faint ring with a plus
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = s * 0.10f
            paint.color = 0x88FFFFFF.toInt()
            canvas.drawCircle(x, y, s * 0.8f, paint)
            canvas.drawLine(x - s * 0.4f, y, x + s * 0.4f, y, paint)
            canvas.drawLine(x, y - s * 0.4f, x, y + s * 0.4f, paint)
        }
    }

    fun hitAt(x: Float, y: Float): Int {
        val dx = x - cx
        val dy = y - cy
        val r = sqrt(dx * dx + dy * dy)
        if (r > radius) return HIT_OUTSIDE
        if (r < radius * 0.36f) return HIT_CENTER
        val ang = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble()))
        // Slice 0 starts at 270-36 = 234 deg. Normalize into
        // [0, 360) with a double remainder: Kotlin's % keeps the
        // dividend's sign, and slice 4's left half (atan2 angles
        // -180..-127) used to stay negative here and collapse to
        // slice 0 — tapping the fifth slice (or its icon) opened
        // the first slice's action (bug reported 2026-12-05).
        val rel = ((ang - 234.0) % 360.0 + 360.0) % 360.0
        return (rel / 72.0).toInt()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                downHit = hitAt(e.x, e.y)
                longFired = false
                if (downHit >= 0) {
                    handler.postDelayed(longRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                } else if (downHit == HIT_CENTER) {
                    handler.postDelayed(centerLongRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longRunnable)
                handler.removeCallbacks(centerLongRunnable)
                if (!longFired) {
                    val hit = hitAt(e.x, e.y)
                    val l = listener
                    if (l != null) {
                        when {
                            hit == HIT_CENTER -> l.onCenterTap()
                            hit == HIT_OUTSIDE -> l.onOutsideTap()
                            hit >= 0 && hit == downHit -> l.onSliceTap(hit)
                        }
                    }
                }
                downHit = HIT_OUTSIDE
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longRunnable)
                handler.removeCallbacks(centerLongRunnable)
                downHit = HIT_OUTSIDE
                return true
            }
            else -> return true
        }
    }

    companion object {
        const val HIT_OUTSIDE = -2
        const val HIT_CENTER = -1
        const val GOLD = 0xFFC9A35F.toInt()  // gold sampled from Achour's logo
        const val NAVY = 0xFF090E25.toInt()  // logo background navy
        private val BRIGHT = intArrayOf(
            0xFF1E88E5.toInt(), // blue
            0xFF43A047.toInt(), // green
            0xFFFB8C00.toInt(), // orange
            0xFF8E24AA.toInt(), // purple
            0xFFE53935.toInt()  // red
        )
    }
}
