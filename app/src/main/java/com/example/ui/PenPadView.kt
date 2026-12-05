package com.example.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver

/**
 * A pad to write lines of handwriting in, made for e-ink. On BOOX tablets the e-ink controller draws the
 * ink itself as the pen moves ([OnyxPen]), with almost no delay; elsewhere each new piece of a stroke is
 * drawn straight into a bitmap and only that is shown again. Fingers go through (to scroll what is
 * under or around it); only the pen writes.
 *
 * Each finished stroke goes to [onStroke] as x, y, t (ms), … in this view's pixels; [clear] empties the pad
 * once the strokes have been read.
 */
@SuppressLint("ViewConstructor")
class PenPadView(context: Context) : View(context) {
    var onStroke: ((FloatArray) -> Unit)? = null
    var onPenDown: (() -> Unit)? = null
    /** Off while something covers the pad: the BOOX pen then draws nowhere. */
    var paused = false
        set(v) { field = v; onyx?.setEnabled(!v && visibility == VISIBLE) }
    /** Ruled lines every so many pixels (0: none). */
    var ruleEvery = 0f
        set(v) { field = v; invalidate() }
    var hint = ""
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val t0 = System.currentTimeMillis()
    private val inkPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.4f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true }
    private val rulePaint = Paint().apply { color = Color.rgb(0xD4, 0xD4, 0xD8); strokeWidth = 1f }
    private val hintPaint = Paint().apply { color = Color.rgb(0x71, 0x71, 0x7A); textSize = 15f * resources.displayMetrics.scaledDensity; isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private var bmp: Bitmap? = null
    private var bmpCanvas: Canvas? = null
    private var empty = true

    // ---- BOOX pen engine
    private var onyx: OnyxPen? = null
    private val penListener = object : OnyxPen.Listener {
        override fun onStroke(points: FloatArray) {
            // x, y, pressure, t per point → x, y, t (from the pad's start, so lines keep their order).
            val n = points.size / 4; if (n == 0) return
            val start = System.currentTimeMillis() - t0 - points[points.size - 1].toLong()
            val out = FloatArray(n * 3)
            for (k in 0 until n) { out[k * 3] = points[k * 4]; out[k * 3 + 1] = points[k * 4 + 1]; out[k * 3 + 2] = start + points[k * 4 + 3] }
            bmpCanvas?.let { drawStroke(it, out) }
            empty = false; invalidate()
            this@PenPadView.onStroke?.invoke(out)
        }
        override fun onErase(points: FloatArray) {}
        override fun onPenUp() {}
    }
    /** Whether the fast BOOX pen engine is in use. */
    val hardwarePen get() = onyx != null

    // The controller's pen area is fixed on the screen, so it is set again whenever the pad moves.
    private val loc = IntArray(2)
    private var lastLoc = Long.MIN_VALUE
    private val moved = ViewTreeObserver.OnPreDrawListener {
        getLocationOnScreen(loc)
        val k = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
        if (k != lastLoc) { lastLoc = k; reopen() }
        true
    }
    private val reopenNow = Runnable { if (width > 0 && height > 0) { onyx?.open(width, height, inkPaint.strokeWidth); onyx?.setEnabled(!paused && visibility == VISIBLE) } }
    private fun reopen() { removeCallbacks(reopenNow); postDelayed(reopenNow, 120) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (onyx == null) onyx = OnyxPen.create(this, penListener)
        viewTreeObserver.addOnPreDrawListener(moved)
        reopen()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(moved)
        removeCallbacks(reopenNow)
        onyx?.close(); onyx = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        onyx?.setEnabled(!paused && isShown)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bmp?.recycle()
        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmpCanvas = Canvas(it) }
        empty = true
        reopen()
    }

    /** Empties the pad (after its strokes were read). */
    fun clear() {
        bmp?.eraseColor(Color.TRANSPARENT)
        empty = true
        invalidate()
        onyx?.refresh()   // the controller's own ink layer too
    }

    private fun drawStroke(c: Canvas, s: FloatArray) {
        if (s.size < 3) return
        if (s.size < 6) { c.drawPoint(s[0], s[1], inkPaint); return }
        var i = 3
        while (i + 1 < s.size) { c.drawLine(s[i - 3], s[i - 2], s[i], s[i + 1], inkPaint); i += 3 }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        if (ruleEvery > 0f) { var y = ruleEvery; while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, rulePaint); y += ruleEvery } }
        if (empty && cur == 0 && hint.isNotEmpty()) canvas.drawText(hint, width / 2f, height / 2f, hintPaint)
        bmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    // ---- elsewhere: drawn by the app, piece by piece
    private var pts = FloatArray(600)
    private var cur = 0   // floats in pts

    private fun isPen(e: MotionEvent) = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER

    private fun add(x: Float, y: Float) {
        if (cur + 3 > pts.size) pts = pts.copyOf(pts.size * 2)
        pts[cur] = x; pts[cur + 1] = y; pts[cur + 2] = (System.currentTimeMillis() - t0).toFloat(); cur += 3
        if (cur >= 6) {
            bmpCanvas?.drawLine(pts[cur - 6], pts[cur - 5], x, y, inkPaint)
            val pad = inkPaint.strokeWidth.toInt() + 2
            @Suppress("DEPRECATION")
            invalidate(minOf(pts[cur - 6], x).toInt() - pad, minOf(pts[cur - 5], y).toInt() - pad, maxOf(pts[cur - 6], x).toInt() + pad, maxOf(pts[cur - 5], y).toInt() + pad)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isPen(e) || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) return false   // fingers scroll
        if (onyx != null) return true   // the BOOX engine has the pen; strokes come from it
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); cur = 0; onPenDown?.invoke(); if (empty) { empty = false; invalidate() }; add(e.x, e.y) }
            MotionEvent.ACTION_MOVE -> { for (i in 0 until e.historySize) add(e.getHistoricalX(i), e.getHistoricalY(i)); add(e.x, e.y) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                add(e.x, e.y)
                if (cur == 3) bmpCanvas?.drawPoint(pts[0], pts[1], inkPaint)
                val s = pts.copyOf(cur); cur = 0
                onStroke?.invoke(s)
            }
        }
        return true
    }
}
