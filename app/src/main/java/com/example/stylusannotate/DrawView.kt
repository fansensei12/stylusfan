package com.example.stylusannotate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Lapisan gambar transparan. Mendukung pena (sensitif tekanan), stabilo,
 * penghapus coretan (juga ujung eraser stylus / tombol S Pen), undo/redo.
 */
class DrawView(context: Context) : View(context) {

    enum class Tool { PEN, HIGHLIGHTER, ERASER }

    private class Pt(val x: Float, val y: Float, val p: Float)
    private class Stroke(val tool: Tool, val color: Int, val width: Float) {
        val pts = ArrayList<Pt>()
    }

    private val density = resources.displayMetrics.density

    var tool = Tool.PEN
    var color = Color.RED
    var baseWidth = 6f * density
    /** true = hanya stylus yang menggambar (palm rejection). */
    var stylusOnly = true
    /** dipanggil setiap ada sentuhan baru di layar (jari maupun stylus). */
    var onTouchDown: (() -> Unit)? = null

    private val strokes = ArrayList<Stroke>()
    private val undoStack = ArrayList<List<Stroke>>()
    private val redoStack = ArrayList<List<Stroke>>()

    private var current: Stroke? = null
    private var activeTool = Tool.PEN
    private var activeId = -1
    private var erased = false
    private var snapshotBefore: List<Stroke>? = null
    private var lastErase: PointF? = null
    private var eraserPos: PointF? = null
    private val eraseRadius = 14f * density

    private var cache: Bitmap? = null
    private var cacheCanvas: Canvas? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xAA000000.toInt()
    }

    // ---------- public API ----------

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.add(ArrayList(strokes))
        strokes.clear()
        strokes.addAll(undoStack.removeAt(undoStack.lastIndex))
        rebuild()
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.add(ArrayList(strokes))
        strokes.clear()
        strokes.addAll(redoStack.removeAt(redoStack.lastIndex))
        rebuild()
    }

    fun clearAll() {
        if (strokes.isEmpty()) return
        pushUndo()
        strokes.clear()
        rebuild()
    }

    /** Bitmap transparan berisi coretan saja, atau null jika kosong. */
    fun exportStrokes(): Bitmap? =
        if (strokes.isEmpty()) null else cache?.copy(Bitmap.Config.ARGB_8888, false)

    // ---------- internals ----------

    private fun pushUndo() {
        undoStack.add(ArrayList(strokes))
        if (undoStack.size > 100) undoStack.removeAt(0)
        redoStack.clear()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            cache?.recycle()
            cache = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cacheCanvas = Canvas(cache!!)
            rebuild()
        }
    }

    private fun rebuild() {
        val c = cacheCanvas ?: return
        cache?.eraseColor(Color.TRANSPARENT)
        strokes.forEach { drawStroke(c, it) }
        invalidate()
    }

    private fun pw(p: Float) = 0.4f + 0.9f * p.coerceIn(0f, 1f)

    private fun drawStroke(c: Canvas, s: Stroke) {
        val pts = s.pts
        if (pts.isEmpty()) return
        if (s.tool == Tool.HIGHLIGHTER) {
            paint.color = (s.color and 0x00FFFFFF) or (0x66 shl 24)
            paint.strokeWidth = s.width * 3f
            if (pts.size == 1) {
                c.drawPoint(pts[0].x, pts[0].y, paint)
            } else {
                val path = Path()
                path.moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) path.lineTo(pts[i].x, pts[i].y)
                c.drawPath(path, paint)
            }
        } else {
            paint.color = s.color
            if (pts.size == 1) {
                paint.strokeWidth = s.width * pw(pts[0].p)
                c.drawPoint(pts[0].x, pts[0].y, paint)
            } else {
                for (i in 1 until pts.size) {
                    paint.strokeWidth = s.width * pw((pts[i - 1].p + pts[i].p) / 2f)
                    c.drawLine(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y, paint)
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        cache?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        current?.let { drawStroke(canvas, it) }
        eraserPos?.let { canvas.drawCircle(it.x, it.y, eraseRadius, cursorPaint) }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) onTouchDown?.invoke()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (activeId != -1) return true
                val idx = e.actionIndex
                val tt = e.getToolType(idx)
                val isStylus = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
                if (stylusOnly && !isStylus) return true // telapak tangan / jari diabaikan
                activeId = e.getPointerId(idx)
                activeTool = if (tt == MotionEvent.TOOL_TYPE_ERASER ||
                    (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                ) Tool.ERASER else tool
                beginStroke(e.getX(idx), e.getY(idx), e.getPressure(idx))
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = e.findPointerIndex(activeId)
                if (idx < 0) return true
                for (h in 0 until e.historySize) {
                    addPoint(e.getHistoricalX(idx, h), e.getHistoricalY(idx, h), e.getHistoricalPressure(idx, h))
                }
                addPoint(e.getX(idx), e.getY(idx), e.getPressure(idx))
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (e.getPointerId(e.actionIndex) == activeId) {
                    addPoint(e.getX(e.actionIndex), e.getY(e.actionIndex), e.getPressure(e.actionIndex))
                    finishStroke()
                    activeId = -1
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (activeId != -1) finishStroke()
                activeId = -1
            }
        }
        return true
    }

    private fun beginStroke(x: Float, y: Float, p: Float) {
        if (activeTool == Tool.ERASER) {
            snapshotBefore = ArrayList(strokes)
            erased = false
            lastErase = PointF(x, y)
            eraserPos = PointF(x, y)
            eraseAt(x, y, x, y)
        } else {
            current = Stroke(activeTool, color, baseWidth).also { it.pts.add(Pt(x, y, p)) }
        }
        invalidate()
    }

    private fun addPoint(x: Float, y: Float, p: Float) {
        if (activeTool == Tool.ERASER) {
            val l = lastErase
            eraseAt(l?.x ?: x, l?.y ?: y, x, y)
            lastErase = PointF(x, y)
            eraserPos = PointF(x, y)
        } else {
            current?.pts?.add(Pt(x, y, p))
        }
    }

    private fun finishStroke() {
        if (activeTool == Tool.ERASER) {
            if (erased) {
                undoStack.add(snapshotBefore ?: emptyList())
                redoStack.clear()
            }
            snapshotBefore = null
            eraserPos = null
        } else {
            current?.let { s ->
                pushUndo()
                strokes.add(s)
                cacheCanvas?.let { drawStroke(it, s) }
            }
            current = null
        }
        invalidate()
    }

    private fun eraseAt(x1: Float, y1: Float, x2: Float, y2: Float) {
        var removed = false
        val it = strokes.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val r = eraseRadius + s.width
            if (s.pts.any { pt -> distToSeg(pt.x, pt.y, x1, y1, x2, y2) <= r }) {
                it.remove()
                removed = true
            }
        }
        if (removed) {
            erased = true
            rebuild()
        }
    }

    private fun distToSeg(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val l2 = dx * dx + dy * dy
        if (l2 == 0f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / l2).coerceIn(0f, 1f)
        return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
    }
}
