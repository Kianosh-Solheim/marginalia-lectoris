package com.example.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewTreeObserver
import kotlin.math.hypot

/**
 * One stroke on the paper: [p] is x, y, t (ms), … in page units; [pr] the pen's pressure (0…1) per point, if
 * known. [kind] 0 ballpoint, 1 fountain pen (width follows the pressure), 2 highlighter (wide, see-through).
 * [width] is the line width in page units.
 */
class PenStroke(var p: FloatArray, var color: Int, var width: Float, val kind: Int, var pr: FloatArray? = null) {
    fun copy() = PenStroke(p.copyOf(), color, width, kind, pr?.copyOf())
    val isHighlight get() = kind == PenPadView.HIGHLIGHTER
}

/**
 * A sheet of paper to write on, made for e-ink. On BOOX tablets the e-ink controller draws the ink itself as
 * the pen moves ([OnyxPen]), with almost no delay; elsewhere the app draws it. Only the pen writes.
 *
 * The paper never runs out: it grows downward as it is written on. Two fingers scroll and pinch to zoom
 * (1×–3×); a single touch (a resting palm) is ignored, and so is any touch while the pen is near.
 *
 * Tools ([tool]): the pen (ballpoint, fountain pen or highlighter, in a colour and width), the eraser (whole
 * strokes; the pen's eraser end works too) and the lasso: draw around strokes to select them, then drag them
 * with the pen, drag the corner square to resize, or delete, copy, recolour or convert them.
 * [undo] takes back any change. [onChanged] is called after each change.
 */
@SuppressLint("ViewConstructor")
class PenPadView(context: Context) : View(context) {
    companion object {
        const val BALLPOINT = 0
        const val FOUNTAIN = 1
        const val HIGHLIGHTER = 2
        const val TOOL_PEN = 0
        const val TOOL_ERASER = 1
        const val TOOL_LASSO = 2
    }

    var onChanged: (() -> Unit)? = null
    /** Each new stroke, x, y, t … on the page (for the web page's own pad). */
    var onStroke: ((FloatArray) -> Unit)? = null
    /** The number of strokes selected with the lasso (0: none). */
    var onSelection: ((Int) -> Unit)? = null
    /** Off while something covers the pad: the BOOX pen then draws nowhere. */
    var paused = false
        set(v) { field = v; updatePen() }
    var tool = TOOL_PEN
        set(v) { if (field == v) return; field = v; if (v != TOOL_LASSO) selectNone(); updatePen(); invalidate() }
    var penKind = BALLPOINT
        set(v) { field = v; applyPen() }
    var penColor = Color.BLACK
        set(v) { field = v; applyPen() }
    /** 0 thin, 1 medium, 2 thick. */
    var penSize = 1
        set(v) { field = v.coerceIn(0, 2); applyPen() }
    /** Ruled lines every so many page units (0: none). */
    var ruleEvery = 0f
        set(v) { field = v; invalidate() }
    var hint = ""
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val t0 = System.currentTimeMillis()
    private val inkPaint = Paint().apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true }
    private val rulePaint = Paint().apply { color = Color.rgb(0xC4, 0xC4, 0xCA); strokeWidth = 1.2f }
    private val hintPaint = Paint().apply { color = Color.rgb(0x71, 0x71, 0x7A); textSize = 15f * resources.displayMetrics.scaledDensity; isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private val bgPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val dashPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f * density; pathEffect = DashPathEffect(floatArrayOf(8 * density, 6 * density), 0f); isAntiAlias = true }
    private val handlePaint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
    private var bmp: Bitmap? = null
    private var bmpCanvas: Canvas? = null

    /** The pen's width in page units. */
    private fun penWidth(kind: Int = penKind, size: Int = penSize) = density * when (kind) {
        HIGHLIGHTER -> floatArrayOf(14f, 20f, 28f)[size]
        FOUNTAIN -> floatArrayOf(2.2f, 3.2f, 4.6f)[size]
        else -> floatArrayOf(1.6f, 2.4f, 3.6f)[size]
    }

    // ---- where the page is: screen = page × zoom − (offX, offY)
    var zoom = 1f; private set
    private var offX = 0f
    private var offY = 0f
    private fun toPageX(x: Float) = (x + offX) / zoom
    private fun toPageY(y: Float) = (y + offY) / zoom
    /** How far down the page is written on, in page units. */
    fun pageHeight(): Float = maxOf(height.toFloat() / zoom, contentBottom() + ruleEvery)
    private fun contentBottom(): Float { var b = 0f; for (s in strokes) { var i = 1; while (i < s.p.size) { if (s.p[i] > b) b = s.p[i]; i += 3 } }; return b }
    /** Keeps the view on the page: sideways only as far as the page is wide, down to a fresh screen below the writing. */
    private fun clampView() {
        offX = offX.coerceIn(0f, maxOf(0f, width * zoom - width))
        val below = (contentBottom() * zoom - height * 0.35f).coerceAtLeast(0f)
        offY = offY.coerceIn(0f, below + height * 0.5f)
    }
    /** Back to the top of the page at 1×. */
    fun resetView() { val z = zoom; zoom = 1f; offX = 0f; offY = 0f; redrawAll(); if (z != 1f) reopen() }

    // ---- the strokes, and what can be undone
    private val strokes = ArrayList<PenStroke>()
    private sealed class Act {
        class Add(val s: PenStroke) : Act()
        class Erase(val items: List<Pair<Int, PenStroke>>) : Act()
        class AddMany(val list: List<PenStroke>) : Act()
        /** Strokes changed in place (moved, resized, recoloured): their points, width and colour before. */
        class Change(val items: List<Change.Was>) : Act() { class Was(val s: PenStroke, val p: FloatArray, val width: Float, val color: Int) }
    }
    private fun was(list: List<PenStroke>) = list.map { Act.Change.Was(it, it.p.copyOf(), it.width, it.color) }
    /** Takes [list] off the page, so that undo puts each back where it was. */
    private fun removeAll(list: Collection<PenStroke>) {
        val ids = list.toHashSet()
        val gone = strokes.withIndex().filter { it.value in ids }.map { it.index to it.value }
        if (gone.isEmpty()) return
        strokes.removeAll(ids); history.add(Act.Erase(gone))
    }
    private val history = ArrayList<Act>()

    fun strokes(): List<PenStroke> = strokes.toList()
    fun isEmpty() = strokes.isEmpty()
    fun canUndo() = history.isNotEmpty()

    fun setStrokes(list: List<PenStroke>) { strokes.clear(); strokes.addAll(list); history.clear(); selectNone(); clampView(); redrawAll() }

    /** Empties the paper. */
    fun clear() {
        if (strokes.isEmpty()) return
        removeAll(strokes.toList()); selectNone(); redrawAll(); onChanged?.invoke()
    }

    fun undo() {
        when (val a = history.removeLastOrNull() ?: return) {
            is Act.Add -> strokes.remove(a.s)
            is Act.Erase -> a.items.sortedBy { it.first }.forEach { (i, s) -> strokes.add(i.coerceAtMost(strokes.size), s) }
            is Act.AddMany -> strokes.removeAll(a.list.toHashSet())
            is Act.Change -> a.items.forEach { w -> w.s.p = w.p; w.s.width = w.width; w.s.color = w.color }
        }
        selectNone(); redrawAll(); onChanged?.invoke()
    }

    /**
     * Strokes as they should be kept, from screen points (x, y, pressure, t): points outside the paper are dropped
     * and a sudden jump (a stray point the pen engine sometimes adds at the edge) splits the stroke, so no straight
     * lines appear that were never written.
     */
    private fun cleaned(s: FloatArray): List<PenStroke> {
        val jump = 56f * density
        val w = width.toFloat(); val h = height.toFloat()
        val out = ArrayList<PenStroke>(); var cur = ArrayList<Float>(); var pr = ArrayList<Float>()
        fun flush() { if (cur.size >= 3) out += PenStroke(cur.toFloatArray(), penColor, penWidth(), penKind, pr.toFloatArray()); cur = ArrayList(); pr = ArrayList() }
        var px = Float.NaN; var py = Float.NaN
        var i = 0
        while (i + 3 < s.size) {
            val x = s[i]; val y = s[i + 1]; val p = s[i + 2]; val t = s[i + 3]; i += 4
            if (x < 1f || y < 1f || x > w - 1f || y > h - 1f) continue
            if (!px.isNaN() && hypot(x - px, y - py) > jump) flush()
            cur.add(toPageX(x)); cur.add(toPageY(y)); cur.add(t); pr.add(p); px = x; py = y
        }
        flush()
        // A lone point next to a split is a stray one, not a dot written on purpose.
        return if (out.size > 1) out.filter { it.p.size > 3 } else out
    }

    private fun added(s: PenStroke) {
        strokes.add(s); history.add(Act.Add(s))
        bmpCanvas?.let { c -> c.save(); c.translate(-offX, -offY); c.scale(zoom, zoom); drawStroke(c, s); c.restore() }
        invalidate()
        onStroke?.invoke(s.p); onChanged?.invoke()
    }

    /** Takes away the strokes passing near (x, y), a point on the page. */
    private fun eraseAt(x: Float, y: Float, gone: MutableList<Pair<Int, PenStroke>>): Boolean {
        val r = 14f * density / zoom
        var any = false
        for (i in strokes.indices.reversed()) {
            val s = strokes[i].p
            var j = 0; var hit = false
            while (j + 1 < s.size) { if (hypot(s[j] - x, s[j + 1] - y) < r + strokes[i].width / 2) { hit = true; break }; j += 3 }
            if (hit) { gone += i to strokes[i]; strokes.removeAt(i); any = true }
        }
        return any
    }

    private fun redrawAll() {
        val c = bmpCanvas
        if (c != null) {
            bmp?.eraseColor(Color.TRANSPARENT)
            c.save(); c.translate(-offX, -offY); c.scale(zoom, zoom)
            val top = offY / zoom; val bottom = (offY + height) / zoom
            // highlighter under the writing
            strokes.forEach { st -> if (st.isHighlight && visible(st, top, bottom)) drawStroke(c, st) }
            strokes.forEach { st -> if (!st.isHighlight && visible(st, top, bottom)) drawStroke(c, st) }
            c.restore()
        }
        invalidate()
        onyx?.refresh()   // the controller's own ink layer too
    }

    private fun visible(s: PenStroke, top: Float, bottom: Float): Boolean {
        val pad = s.width + 20
        var i = 1; while (i < s.p.size) { if (s.p[i] >= top - pad && s.p[i] <= bottom + pad) return true; i += 3 }; return false
    }

    private fun drawStroke(c: Canvas, s: PenStroke) {
        val p = s.p
        if (p.size < 3) return
        inkPaint.color = s.color
        inkPaint.alpha = if (s.isHighlight) 80 else 255
        inkPaint.strokeCap = if (s.isHighlight) Paint.Cap.SQUARE else Paint.Cap.ROUND
        inkPaint.strokeWidth = s.width
        if (p.size < 6) { c.drawPoint(p[0], p[1], inkPaint); return }
        val pr = s.pr
        if (s.kind == FOUNTAIN && pr != null && pr.size == p.size / 3) {
            // the line swells with the pressure, segment by segment
            var i = 3
            while (i + 1 < p.size) {
                val k = i / 3
                inkPaint.strokeWidth = s.width * (0.35f + 0.9f * ((pr[k - 1] + pr[k]) / 2f))
                c.drawLine(p[i - 3], p[i - 2], p[i], p[i + 1], inkPaint); i += 3
            }
            return
        }
        val path = Path(); path.moveTo(p[0], p[1])
        var i = 3
        while (i + 1 < p.size) { path.lineTo(p[i], p[i + 1]); i += 3 }
        c.drawPath(path, inkPaint)
    }

    // ---- BOOX pen engine, held open the whole time the paper is shown (as Notable does), so every stroke is
    // drawn by the e-ink controller at once. While it draws, the rest of the screen is not updated: the page
    // asks for [holdOff] whenever its buttons or text change, and the pen comes back a moment later.
    private var onyx: OnyxPen? = null
    private val penListener = object : OnyxPen.Listener {
        override fun onStroke(points: FloatArray) {
            // x, y, pressure, t per point (t from the stroke's start) → t from the pad's start, so strokes keep their order.
            val n = points.size / 4; if (n == 0) return
            penAt = System.currentTimeMillis()
            val start = System.currentTimeMillis() - t0 - points[points.size - 1]
            for (k in 0 until n) points[k * 4 + 3] += start
            cleaned(points).forEach { added(it) }
        }
        override fun onErase(points: FloatArray) {
            val gone = ArrayList<Pair<Int, PenStroke>>()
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
        val on = onyx != null && !paused && tool == TOOL_PEN && !heldOff && isShown
        if (on == penOn) return
        penOn = on
        onyx?.setEnabled(on)
        if (!on) { OnyxPen.showWindow(this); invalidate(); rootView?.invalidate() }
    }

    private fun applyPen() { onyx?.setPen(penKind, penColor, penWidth() * zoom) }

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
        applyPen()
        onyx?.open(width, height, penWidth() * zoom)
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

    override fun onDraw(canvas: Canvas) {
        // Only this view's own area: in Compose a view is drawn without a clip, and drawColor would paint the
        // whole window white (which hid the note's text and buttons above the paper).
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (ruleEvery > 0f) {
            val step = ruleEvery * zoom
            var y = step - (offY % step)
            while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, rulePaint); y += step }
        }
        if (strokes.isEmpty() && cur == 0 && hint.isNotEmpty()) canvas.drawText(hint, width / 2f, (ruleEvery.takeIf { it > 0 }?.let { it * 2 - 12 * density } ?: (height / 2f)) * zoom - offY, hintPaint)
        bmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        // the lasso being drawn, and the selection's frame with its resize corner
        if (lassoN >= 4) {
            val path = Path(); path.moveTo(lasso[0] * zoom - offX, lasso[1] * zoom - offY)
            var i = 2; while (i + 1 < lassoN) { path.lineTo(lasso[i] * zoom - offX, lasso[i + 1] * zoom - offY); i += 2 }
            canvas.drawPath(path, dashPaint)
        }
        selBox()?.let { b ->
            val r = RectF(b.left * zoom - offX, b.top * zoom - offY, b.right * zoom - offX, b.bottom * zoom - offY)
            canvas.drawRect(r, dashPaint)
            val hs = 11 * density
            canvas.drawRect(r.right - hs, r.bottom - hs, r.right + hs, r.bottom + hs, handlePaint)
        }
    }

    // ---- the lasso
    private val selected = ArrayList<PenStroke>()
    private var lasso = FloatArray(400)   // x, y … on the page
    private var lassoN = 0
    private var dragMode = 0              // 0 lasso, 1 move, 2 resize
    private var dragX = 0f
    private var dragY = 0f
    private var dragBox: RectF? = null
    private var dragOrig: List<Pair<FloatArray, Float>>? = null   // points and width of each selected stroke when the drag began

    fun selected(): List<PenStroke> = selected.toList()

    private fun selectNone() {
        if (selected.isEmpty() && lassoN == 0) return
        selected.clear(); lassoN = 0; invalidate(); onSelection?.invoke(0)
    }
    fun clearSelection() = selectNone()

    private fun selBox(): RectF? {
        if (selected.isEmpty()) return null
        val b = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (s in selected) { var i = 0; while (i + 1 < s.p.size) { b.union(s.p[i], s.p[i + 1]); i += 3 } }
        val m = 10 * density / zoom
        b.inset(-m, -m)
        return b
    }

    private fun inside(poly: FloatArray, n: Int, x: Float, y: Float): Boolean {
        var c = false; var j = n - 2; var i = 0
        while (i < n) {
            val xi = poly[i]; val yi = poly[i + 1]; val xj = poly[j]; val yj = poly[j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i; i += 2
        }
        return c
    }

    private fun lassoDone() {
        selected.clear()
        if (lassoN >= 6) for (s in strokes) {
            var inn = 0; var all = 0; var i = 0
            while (i + 1 < s.p.size) { all++; if (inside(lasso, lassoN, s.p[i], s.p[i + 1])) inn++; i += 3 }
            if (all > 0 && inn * 10 >= all * 6) selected += s
        }
        lassoN = 0
        invalidate(); onSelection?.invoke(selected.size)
    }

    fun deleteSelection() {
        if (selected.isEmpty()) return
        removeAll(selected); selected.clear()
        redrawAll(); onSelection?.invoke(0); onChanged?.invoke()
    }

    fun copySelection() {
        if (selected.isEmpty()) return
        val d = 28 * density
        val copies = selected.map { s -> s.copy().also { c -> var i = 0; while (i + 1 < c.p.size) { c.p[i] += d; c.p[i + 1] += d; i += 3 } } }
        strokes.addAll(copies); history.add(Act.AddMany(copies)); selected.clear(); selected.addAll(copies)
        clampView(); redrawAll(); onSelection?.invoke(selected.size); onChanged?.invoke()
    }

    fun recolorSelection(color: Int) {
        if (selected.isEmpty()) return
        history.add(Act.Change(was(selected)))
        selected.forEach { it.color = color }
        redrawAll(); onChanged?.invoke()
    }

    private fun lassoTouch(e: MotionEvent) {
        val x = toPageX(e.x); val y = toPageY(e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val b = selBox()
                val hs = 22 * density / zoom
                dragMode = when {
                    b != null && hypot(x - b.right, y - b.bottom) < hs -> 2
                    b != null && b.contains(x, y) -> 1
                    else -> 0
                }
                if (dragMode == 0) { selected.clear(); onSelection?.invoke(0); lassoN = 0; addLasso(x, y) }
                else {
                    history.add(Act.Change(was(selected)))
                    dragX = x; dragY = y; dragBox = b; dragOrig = selected.map { it.p.copyOf() to it.width }
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0) { for (i in 0 until e.historySize) addLasso(toPageX(e.getHistoricalX(i)), toPageY(e.getHistoricalY(i))); addLasso(x, y); invalidate(); return }
                val orig = dragOrig ?: return; val b = dragBox ?: return
                if (dragMode == 1) {
                    val dx = x - dragX; val dy = y - dragY
                    selected.forEachIndexed { k, s -> val o = orig[k].first; var i = 0; while (i + 1 < o.size) { s.p[i] = o[i] + dx; s.p[i + 1] = o[i + 1] + dy; i += 3 } }
                } else {
                    // resize from the top-left corner, keeping the shape
                    val w0 = (b.right - b.left).coerceAtLeast(1f); val h0 = (b.bottom - b.top).coerceAtLeast(1f)
                    val f = maxOf((x - b.left) / w0, (y - b.top) / h0).coerceIn(0.2f, 6f)
                    selected.forEachIndexed { k, s ->
                        val o = orig[k].first; var i = 0
                        while (i + 1 < o.size) { s.p[i] = b.left + (o[i] - b.left) * f; s.p[i + 1] = b.top + (o[i + 1] - b.top) * f; i += 3 }
                        s.width = orig[k].second * f
                    }
                }
                redrawAll()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode == 0) lassoDone()
                else { dragOrig = null; dragBox = null; clampView(); redrawAll(); onChanged?.invoke() }
            }
        }
    }

    private fun addLasso(x: Float, y: Float) {
        if (lassoN + 2 > lasso.size) lasso = lasso.copyOf(lasso.size * 2)
        lasso[lassoN] = x; lasso[lassoN + 1] = y; lassoN += 2
    }

    // ---- elsewhere (and erasing): drawn by the app, piece by piece
    private var pts = FloatArray(800)   // x, y, pressure, t on the screen
    private var cur = 0                 // floats in pts
    private var gone: MutableList<Pair<Int, PenStroke>>? = null

    private fun isPen(e: MotionEvent) = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
    private fun isEraser(e: MotionEvent) = tool == TOOL_ERASER || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER ||
        (e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0

    private fun add(x: Float, y: Float, p: Float) {
        if (cur + 4 > pts.size) pts = pts.copyOf(pts.size * 2)
        pts[cur] = x; pts[cur + 1] = y; pts[cur + 2] = p; pts[cur + 3] = (System.currentTimeMillis() - t0).toFloat(); cur += 4
        if (cur >= 8) {
            inkPaint.color = penColor; inkPaint.alpha = if (penKind == HIGHLIGHTER) 80 else 255; inkPaint.strokeWidth = penWidth() * zoom
            bmpCanvas?.drawLine(pts[cur - 8], pts[cur - 7], x, y, inkPaint)
            val pad = (penWidth() * zoom).toInt() + 2
            @Suppress("DEPRECATION")
            invalidate(minOf(pts[cur - 8], x).toInt() - pad, minOf(pts[cur - 7], y).toInt() - pad, maxOf(pts[cur - 8], x).toInt() + pad, maxOf(pts[cur - 7], y).toInt() + pad)
        }
    }

    // ---- fingers: two pan and pinch (the pen engine steps aside while they move the page)
    // Palm rejection: a single touch (a resting hand) does nothing, and no touch counts while the pen is near the
    // screen or was just used.
    private var lastFx = 0f
    private var lastFy = 0f
    private var anchored = false
    private var penAt = 0L
    private fun penNear() = System.currentTimeMillis() - penAt < 1200
    private var gesture = false
    private var pendingZoom = false
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val z = (zoom * d.scaleFactor).coerceIn(1f, 3f)
            // keep the point under the fingers where it is
            val px = toPageX(d.focusX); val py = toPageY(d.focusY)
            zoom = z; offX = px * z - d.focusX; offY = py * z - d.focusY
            clampView(); redrawAll(); pendingZoom = true
            return true
        }
    })

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (isPen(e)) penAt = System.currentTimeMillis()
        return super.onHoverEvent(e)
    }

    private fun onFinger(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { gesture = false; anchored = false }
        if (!gesture) {
            if (e.pointerCount < 2 || penNear()) return true   // a palm, or a touch while writing: ignored
            gesture = true; anchored = false
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        holdOff()
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> anchored = false   // re-anchor on the next move
            MotionEvent.ACTION_MOVE -> {
                // the middle of the fingers moves the page (pinch zoom keeps that point still on its own)
                var cx = 0f; var cy = 0f
                for (i in 0 until e.pointerCount) { cx += e.getX(i); cy += e.getY(i) }
                cx /= e.pointerCount; cy /= e.pointerCount
                if (anchored && !pinch.isInProgress) { offX -= cx - lastFx; offY -= cy - lastFy; clampView(); redrawAll() }
                lastFx = cx; lastFy = cy; anchored = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gesture = false; anchored = false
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
                    if (g.isNotEmpty()) { selected.removeAll(g.map { it.second }.toSet()); history.add(Act.Erase(g)); redrawAll(); onSelection?.invoke(selected.size); onChanged?.invoke() }
                }
            }
            return true
        }
        if (tool == TOOL_LASSO) { lassoTouch(e); return true }
        if (penOn) return true   // the BOOX engine has the pen; strokes come from it
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); cur = 0; add(e.x, e.y, e.pressure); if (strokes.isEmpty()) invalidate() }
            MotionEvent.ACTION_MOVE -> { for (i in 0 until e.historySize) add(e.getHistoricalX(i), e.getHistoricalY(i), e.getHistoricalPressure(i)); add(e.x, e.y, e.pressure) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                add(e.x, e.y, e.pressure)
                val raw = pts.copyOf(cur); cur = 0
                cleaned(raw).forEach { s -> strokes.add(s); history.add(Act.Add(s)); onStroke?.invoke(s.p) }
                redrawAll()
                onChanged?.invoke()
            }
        }
        return true
    }
}
