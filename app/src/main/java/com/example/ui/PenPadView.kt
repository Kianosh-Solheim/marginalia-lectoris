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
import kotlin.math.hypot

/**
 * A sheet of paper to write on, made for e-ink. On BOOX tablets the e-ink controller draws the ink itself as
 * the pen moves ([OnyxPen]), with almost no delay; elsewhere each new piece of a stroke is drawn straight into
 * a bitmap and only that is shown again. Fingers go through; only the pen writes. The pen's eraser end, or
 * [erasing] with the pen, takes away whole strokes; [undo] takes back the last stroke or erasing.
 *
 * Strokes are x, y, t (ms), … in this view's pixels. [onChanged] is called after each change.
 */
@SuppressLint("ViewConstructor")
class PenPadView(context: Context) : View(context) {
    var onStroke: ((FloatArray) -> Unit)? = null
    var onChanged: (() -> Unit)? = null
    /** Off while something covers the pad: the BOOX pen then draws nowhere. */
    var paused = false
        set(v) { field = v; updatePen() }
    /** The pen erases instead of writing. */
    var erasing = false
        set(v) { field = v; updatePen() }
    /** Ruled lines every so many pixels (0: none). */
    var ruleEvery = 0f
        set(v) { field = v; invalidate() }
    var hint = ""
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val t0 = System.currentTimeMillis()
    private val inkPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.4f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true }
    private val rulePaint = Paint().apply { color = Color.rgb(0xC4, 0xC4, 0xCA); strokeWidth = 1.2f }
    private val hintPaint = Paint().apply { color = Color.rgb(0x71, 0x71, 0x7A); textSize = 15f * resources.displayMetrics.scaledDensity; isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private val bgPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
    private var bmp: Bitmap? = null
    private var bmpCanvas: Canvas? = null

    // ---- the strokes, and what can be undone
    private val strokes = ArrayList<FloatArray>()
    private sealed class Act { class Add(val s: FloatArray) : Act(); class Erase(val items: List<Pair<Int, FloatArray>>) : Act() }
    private val history = ArrayList<Act>()

    fun strokes(): List<FloatArray> = strokes.toList()
    fun isEmpty() = strokes.isEmpty()
    fun canUndo() = history.isNotEmpty()

    fun setStrokes(list: List<FloatArray>) { strokes.clear(); strokes.addAll(list); history.clear(); redrawAll() }

    /** Empties the paper (after its strokes were read). */
    fun clear() { strokes.clear(); history.clear(); redrawAll(); onChanged?.invoke() }

    fun undo() {
        when (val a = history.removeLastOrNull() ?: return) {
            is Act.Add -> strokes.remove(a.s)
            is Act.Erase -> a.items.sortedBy { it.first }.forEach { (i, s) -> strokes.add(i.coerceAtMost(strokes.size), s) }
        }
        redrawAll(); onChanged?.invoke()
    }

    /**
     * A stroke as it should be kept: points outside the paper are dropped and a sudden jump (a stray point the
     * pen engine sometimes adds at the edge, or one left over from the stroke before) splits it, so no straight
     * lines appear that were never written.
     */
    private fun cleaned(s: FloatArray): List<FloatArray> {
        val jump = 56f * density
        val w = width.toFloat(); val h = height.toFloat()
        val out = ArrayList<FloatArray>(); var cur = ArrayList<Float>()
        var px = Float.NaN; var py = Float.NaN
        var i = 0
        while (i + 2 < s.size) {
            val x = s[i]; val y = s[i + 1]; val t = s[i + 2]; i += 3
            if (x < 1f || y < 1f || x > w - 1f || y > h - 1f) continue
            if (!px.isNaN() && hypot(x - px, y - py) > jump) { if (cur.size >= 3) out += cur.toFloatArray(); cur = ArrayList() }
            cur.add(x); cur.add(y); cur.add(t); px = x; py = y
        }
        if (cur.size >= 3) out += cur.toFloatArray()
        // A lone point next to a split is a stray one, not a dot written on purpose.
        return if (out.size > 1) out.filter { it.size > 3 } else out
    }

    private fun added(s: FloatArray) {
        strokes.add(s); history.add(Act.Add(s))
        bmpCanvas?.let { drawStroke(it, s) }
        invalidate()
        onStroke?.invoke(s); onChanged?.invoke()
    }

    /** Takes away the strokes passing near (x, y). */
    private fun eraseAt(x: Float, y: Float, gone: MutableList<Pair<Int, FloatArray>>): Boolean {
        val r = 14f * density
        var any = false
        for (i in strokes.indices.reversed()) {
            val s = strokes[i]
            var j = 0; var hit = false
            while (j + 1 < s.size) { if (hypot(s[j] - x, s[j + 1] - y) < r) { hit = true; break }; j += 3 }
            if (hit) { gone += i to s; strokes.removeAt(i); any = true }
        }
        return any
    }

    private fun redrawAll() {
        val c = bmpCanvas
        if (c != null) { bmp?.eraseColor(Color.TRANSPARENT); strokes.forEach { drawStroke(c, it) } }
        invalidate()
        onyx?.refresh()   // the controller's own ink layer too
    }

    // ---- BOOX pen engine, held open the whole time the paper is shown (as Notable does), so every stroke is
    // drawn by the e-ink controller at once. While it draws, the rest of the screen is not updated: the page
    // asks for [holdOff] whenever its buttons or text change, and the pen comes back a moment later.
    private var onyx: OnyxPen? = null
    private val penListener = object : OnyxPen.Listener {
        override fun onStroke(points: FloatArray) {
            // x, y, pressure, t per point → x, y, t (from the pad's start, so strokes keep their order).
            val n = points.size / 4; if (n == 0) return
            val start = System.currentTimeMillis() - t0 - points[points.size - 1].toLong()
            val out = FloatArray(n * 3)
            for (k in 0 until n) { out[k * 3] = points[k * 4]; out[k * 3 + 1] = points[k * 4 + 1]; out[k * 3 + 2] = start + points[k * 4 + 3] }
            cleaned(out).forEach { added(it) }
        }
        override fun onErase(points: FloatArray) {
            val gone = ArrayList<Pair<Int, FloatArray>>()
            for (k in 0 until points.size / 2) eraseAt(points[k * 2], points[k * 2 + 1], gone)
            if (gone.isNotEmpty()) { history.add(Act.Erase(gone)); redrawAll(); onChanged?.invoke() } else onyx?.refresh()
        }
        override fun onPenUp() {}
    }
    /** Whether the fast BOOX pen engine is in use. */
    val hardwarePen get() = onyx != null

    private var heldOff = false
    private var penOn = false
    private val resume = Runnable { heldOff = false; updatePen() }

    private fun updatePen() {
        val on = onyx != null && !paused && !erasing && !heldOff && isShown
        if (on == penOn) return
        penOn = on
        onyx?.setEnabled(on)
        if (!on) { OnyxPen.showWindow(this); invalidate(); rootView?.invalidate() }
    }

    /** Lets the screen around the paper update: the pen is off now, and back [ms] after the last call. */
    fun holdOff(ms: Long = 900) {
        heldOff = true; updatePen()
        removeCallbacks(resume); postDelayed(resume, ms)
    }
    /** The same, a little longer (before converting). */
    fun disarm() = holdOff(1500)

    /** A session over the paper: a fresh helper each time (closing one unbinds it from this view). */
    private val openNow = Runnable {
        if (!isAttachedToWindow || width <= 0 || height <= 0 || !OnyxPen.isBoox()) return@Runnable
        onyx?.close()
        onyx = OnyxPen.create(this, penListener)
        onyx?.setEnabled(false)   // opened off, then switched on below if nothing holds it back
        onyx?.open(width, height, inkPaint.strokeWidth)
        penOn = false; updatePen()
    }
    private fun reopen() { removeCallbacks(openNow); postDelayed(openNow, 150) }

    // The controller's pen area is fixed on the screen, so the session is opened again when the paper moves.
    private val loc = IntArray(2)
    private var lastLoc = Long.MIN_VALUE
    private val moved = ViewTreeObserver.OnPreDrawListener {
        getLocationOnScreen(loc)
        val k = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
        if (k != lastLoc) { lastLoc = k; reopen() }
        true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(moved)
        reopen()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(moved)
        removeCallbacks(openNow); removeCallbacks(resume)
        onyx?.close(); onyx = null; penOn = false
        OnyxPen.showWindow(this)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updatePen()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bmp?.recycle()
        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmpCanvas = Canvas(it) }
        redrawAll()
        reopen()
    }

    private fun drawStroke(c: Canvas, s: FloatArray) {
        if (s.size < 3) return
        if (s.size < 6) { c.drawPoint(s[0], s[1], inkPaint); return }
        var i = 3
        while (i + 1 < s.size) { c.drawLine(s[i - 3], s[i - 2], s[i], s[i + 1], inkPaint); i += 3 }
    }

    override fun onDraw(canvas: Canvas) {
        // Only this view's own area: in Compose a view is drawn without a clip, and drawColor would paint the
        // whole window white (which hid the note's text and buttons above the paper).
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (ruleEvery > 0f) { var y = ruleEvery; while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, rulePaint); y += ruleEvery } }
        if (strokes.isEmpty() && cur == 0 && hint.isNotEmpty()) canvas.drawText(hint, width / 2f, ruleEvery.takeIf { it > 0 }?.let { it * 2 - 12 * density } ?: (height / 2f), hintPaint)
        bmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    // ---- elsewhere (and erasing): drawn by the app, piece by piece
    private var pts = FloatArray(600)
    private var cur = 0   // floats in pts
    private var gone: MutableList<Pair<Int, FloatArray>>? = null

    private fun isPen(e: MotionEvent) = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
    private fun isEraser(e: MotionEvent) = erasing || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER ||
        (e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0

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
        if (!isPen(e)) return false   // fingers scroll and tap
        if (isEraser(e)) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); gone = ArrayList() }
                MotionEvent.ACTION_MOVE -> gone?.let { g -> for (i in 0 until e.historySize) eraseAt(e.getHistoricalX(i), e.getHistoricalY(i), g); if (eraseAt(e.x, e.y, g)) redrawAll() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> gone?.let { g ->
                    eraseAt(e.x, e.y, g); gone = null
                    if (g.isNotEmpty()) { history.add(Act.Erase(g)); redrawAll(); onChanged?.invoke() }
                }
            }
            return true
        }
        if (penOn) return true   // the BOOX engine has the pen; strokes come from it
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); cur = 0; add(e.x, e.y); if (strokes.isEmpty()) invalidate() }
            MotionEvent.ACTION_MOVE -> { for (i in 0 until e.historySize) add(e.getHistoricalX(i), e.getHistoricalY(i)); add(e.x, e.y) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                add(e.x, e.y)
                val raw = pts.copyOf(cur); cur = 0
                val parts = cleaned(raw)
                parts.forEach { s -> strokes.add(s); history.add(Act.Add(s)); onStroke?.invoke(s) }
                if (parts.size != 1 || parts[0].size != raw.size) redrawAll()
                else if (raw.size == 3) bmpCanvas?.drawPoint(raw[0], raw[1], inkPaint)
                invalidate()
                onChanged?.invoke()
            }
        }
        return true
    }
}
