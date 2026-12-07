package com.example.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewTreeObserver
import kotlin.math.hypot

/**
 * A sheet of paper to write on, made for e-ink. On BOOX tablets the e-ink controller draws the ink itself as
 * the pen moves ([OnyxPen]), with almost no delay; elsewhere each new piece of a stroke is drawn straight into
 * a bitmap and only that is shown again. Fingers go through; only the pen writes. The pen's eraser end, or
 * [erasing] with the pen, takes away whole strokes; [undo] takes back the last stroke or erasing.
 *
 * The paper never runs out: it grows downward as it is written on. Two fingers scroll and pinch to
 * zoom (1×–3×); the pen only writes. Strokes are x, y, t (ms), … in page units (this view's pixels at 1×, from
 * the top of the page). [onChanged] is called after each change.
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

    // ---- where the page is: screen = page × zoom − (scrollX, scrollY)
    var zoom = 1f; private set
    private var offX = 0f
    private var offY = 0f
    private fun toPageX(x: Float) = (x + offX) / zoom
    private fun toPageY(y: Float) = (y + offY) / zoom
    /** How far down the page is written on, in page units. */
    fun pageHeight(): Float = maxOf(height.toFloat() / zoom, contentBottom() + ruleEvery)
    private fun contentBottom(): Float { var b = 0f; for (s in strokes) { var i = 1; while (i < s.size) { if (s[i] > b) b = s[i]; i += 3 } }; return b }
    /** Keeps the view on the page: sideways only as far as the page is wide, down to a fresh screen below the writing. */
    private fun clampView() {
        offX = offX.coerceIn(0f, maxOf(0f, width * zoom - width))
        val below = (contentBottom() * zoom - height * 0.35f).coerceAtLeast(0f)
        offY = offY.coerceIn(0f, maxOf(below, 0f) + height * 0.5f)
    }
    /** Back to the top of the page at 1×. */
    fun resetView() { val z = zoom; zoom = 1f; offX = 0f; offY = 0f; redrawAll(); if (z != 1f) reopen() }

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
     * lines appear that were never written. Takes screen points; gives page points.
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
            cur.add(toPageX(x)); cur.add(toPageY(y)); cur.add(t); px = x; py = y
        }
        if (cur.size >= 3) out += cur.toFloatArray()
        // A lone point next to a split is a stray one, not a dot written on purpose.
        return if (out.size > 1) out.filter { it.size > 3 } else out
    }

    private fun added(s: FloatArray) {
        strokes.add(s); history.add(Act.Add(s))
        bmpCanvas?.let { c -> c.save(); c.translate(-offX, -offY); c.scale(zoom, zoom); drawStroke(c, s); c.restore() }
        invalidate()
        onStroke?.invoke(s); onChanged?.invoke()
    }

    /** Takes away the strokes passing near (x, y), a point on the page. */
    private fun eraseAt(x: Float, y: Float, gone: MutableList<Pair<Int, FloatArray>>): Boolean {
        val r = 14f * density / zoom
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
        if (c != null) {
            bmp?.eraseColor(Color.TRANSPARENT)
            c.save(); c.translate(-offX, -offY); c.scale(zoom, zoom)
            val top = offY / zoom; val bottom = (offY + height) / zoom
            strokes.forEach { st -> if (visible(st, top, bottom)) drawStroke(c, st) }
            c.restore()
        }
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
            penAt = System.currentTimeMillis()
            val start = System.currentTimeMillis() - t0 - points[points.size - 1].toLong()
            val out = FloatArray(n * 3)
            for (k in 0 until n) { out[k * 3] = points[k * 4]; out[k * 3 + 1] = points[k * 4 + 1]; out[k * 3 + 2] = start + points[k * 4 + 3] }
            cleaned(out).forEach { added(it) }
        }
        override fun onErase(points: FloatArray) {
            val gone = ArrayList<Pair<Int, FloatArray>>()
            for (k in 0 until points.size / 2) eraseAt(toPageX(points[k * 2]), toPageY(points[k * 2 + 1]), gone)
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
        onyx?.open(width, height, inkPaint.strokeWidth * zoom)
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
        clampView(); redrawAll()
        reopen()
    }

    private fun visible(s: FloatArray, top: Float, bottom: Float): Boolean {
        var i = 1; while (i < s.size) { if (s[i] >= top - 20 && s[i] <= bottom + 20) return true; i += 3 }; return false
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
        if (ruleEvery > 0f) {
            val step = ruleEvery * zoom
            var y = step - (offY % step); if (offY < step) y = step - offY
            while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, rulePaint); y += step }
        }
        if (strokes.isEmpty() && cur == 0 && hint.isNotEmpty()) canvas.drawText(hint, width / 2f, (ruleEvery.takeIf { it > 0 }?.let { it * 2 - 12 * density } ?: (height / 2f)) * zoom - offY, hintPaint)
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
            bmpCanvas?.let { c -> c.save(); c.scale(zoom, zoom); c.drawLine(pts[cur - 6] / zoom, pts[cur - 5] / zoom, x / zoom, y / zoom, inkPaint); c.restore() }
            val pad = (inkPaint.strokeWidth * zoom).toInt() + 2
            @Suppress("DEPRECATION")
            invalidate(minOf(pts[cur - 6], x).toInt() - pad, minOf(pts[cur - 5], y).toInt() - pad, maxOf(pts[cur - 6], x).toInt() + pad, maxOf(pts[cur - 5], y).toInt() + pad)
        }
    }

    // ---- fingers: one scrolls, two pinch to zoom (the pen engine steps aside while they move the page)
    private var lastFx = 0f
    private var lastFy = 0f
    private var fingerId = -1
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val z = (zoom * d.scaleFactor).coerceIn(1f, 3f)
            // keep the point under the fingers where it is
            val px = toPageX(d.focusX); val py = toPageY(d.focusY)
            zoomTo(z, px * z - d.focusX, py * z - d.focusY)
            return true
        }
    })
    private var pendingZoom = false
    private fun zoomTo(z: Float, ox: Float, oy: Float) {
        zoom = z; offX = ox; offY = oy; clampView(); redrawAll(); pendingZoom = true
    }

    // Palm rejection: a single touch (a resting hand) does nothing, and no touch counts while the pen is near the
    // screen or was just used. Two fingers pan and pinch.
    private var penAt = 0L
    private fun penNear() = System.currentTimeMillis() - penAt < 1200
    private var gesture = false

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (isPen(e)) penAt = System.currentTimeMillis()
        return super.onHoverEvent(e)
    }

    private fun onFinger(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { gesture = false; fingerId = -1 }
        if (!gesture) {
            if (e.pointerCount < 2 || penNear()) return true   // a palm, or a touch while writing: ignored
            gesture = true; fingerId = -1
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        holdOff()
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> fingerId = -1   // re-anchor on the next move
            MotionEvent.ACTION_MOVE -> {
                // the middle of the fingers moves the page (pinch zoom keeps that point still on its own)
                var cx = 0f; var cy = 0f
                for (i in 0 until e.pointerCount) { cx += e.getX(i); cy += e.getY(i) }
                cx /= e.pointerCount; cy /= e.pointerCount
                if (fingerId == -1) { fingerId = e.pointerCount; lastFx = cx; lastFy = cy }
                else {
                    if (!pinch.isInProgress) { offX -= cx - lastFx; offY -= cy - lastFy; clampView(); redrawAll() }
                    lastFx = cx; lastFy = cy
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gesture = false; fingerId = -1
                if (pendingZoom) { pendingZoom = false; reopen() }   // the pen's line width follows the zoom
            }
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isPen(e)) return onFinger(e)
        penAt = System.currentTimeMillis()
        if (isEraser(e)) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); gone = ArrayList() }
                MotionEvent.ACTION_MOVE -> gone?.let { g ->
                    for (i in 0 until e.historySize) eraseAt(toPageX(e.getHistoricalX(i)), toPageY(e.getHistoricalY(i)), g)
                    if (eraseAt(toPageX(e.x), toPageY(e.y), g)) redrawAll()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> gone?.let { g ->
                    eraseAt(toPageX(e.x), toPageY(e.y), g); gone = null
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
                redrawAll()
                onChanged?.invoke()
            }
        }
        return true
    }
}
