package com.mtarjma.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.View
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One translated paragraph: the original lines to paint over, and the Arabic layout drawn in their place. */
class Patch(val erase: List<Pair<RectF, Int>>, val layout: StaticLayout, val x: Float, val y: Float)

class PatchView(c: Context) : View(c) {
    private var list: List<Patch> = emptyList()
    private val fill = Paint()

    fun show(p: List<Patch>) { list = p; invalidate() }
    fun clear() { list = emptyList(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        for (p in list) for ((r, col) in p.erase) { fill.color = col; canvas.drawRect(r, fill) }
        for (p in list) { canvas.save(); canvas.translate(p.x, p.y); p.layout.draw(canvas); canvas.restore() }
    }
}

/** The small, faint toggle dot on the screen edge. state: 0 off, 1 on, 2 working (white ring). */
class DotView(c: Context) : View(c) {
    var state = 0
        set(v) {
            field = v
            alpha = when (v) { 0 -> 0.35f; 1 -> 0.8f; else -> 1f }
            invalidate()
        }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6C4DFF.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * c.resources.displayMetrics.density
    }

    init { alpha = 0.35f }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = width * 0.25f
        canvas.drawCircle(cx, cy, r, p)
        if (state == 2) canvas.drawCircle(cx, cy, r * 0.6f, ring)
    }
}

/** A piece of text to translate: its words, the box around it and the original line boxes. */
class Seg(val text: String, val box: Rect, val lines: List<Rect>)

object Segments {
    /**
     * One segment per paragraph. A line that has a wide gap inside it (a sentence next to a formula, for example)
     * is cut at the gap so each piece is translated, or left alone, on its own.
     */
    fun of(t: Text): List<Seg> {
        val out = ArrayList<Seg>()
        for (b in t.textBlocks) {
            val lines = b.lines.filter { it.boundingBox != null }
            val box = b.boundingBox
            if (lines.isEmpty() || box == null) continue
            if (lines.any { runs(it).size > 1 }) {
                for (l in lines) for (r in runs(l)) {
                    val u = Rect(r[0].boundingBox!!)
                    r.forEach { u.union(it.boundingBox!!) }
                    out.add(Seg(r.joinToString(" ") { it.text }, u, listOf(u)))
                }
            } else {
                out.add(Seg(b.text, box, lines.map { it.boundingBox!! }))
            }
        }
        return out
    }

    private fun runs(l: Text.Line): List<List<Text.Element>> {
        val els = l.elements.filter { it.boundingBox != null }.sortedBy { it.boundingBox!!.left }
        if (els.isEmpty()) return emptyList()
        val gapMax = l.boundingBox!!.height() * 1.5f
        val res = ArrayList<MutableList<Text.Element>>()
        res.add(mutableListOf(els[0]))
        for (i in 1 until els.size) {
            val gap = els[i].boundingBox!!.left - els[i - 1].boundingBox!!.right
            if (gap > gapMax) res.add(mutableListOf(els[i])) else res.last().add(els[i])
        }
        return res
    }
}

object Painter {
    private fun area(b: Bitmap, r: Rect, pad: Int) =
        Rect(max(0, r.left - pad), max(0, r.top - pad), min(b.width, r.right + pad), min(b.height, r.bottom + pad))

    /** Median colour of a thin ring just outside the text = the real background behind it. */
    private fun background(b: Bitmap, r: Rect): Int {
        val a = area(b, r, 3)
        val w = a.width(); val h = a.height()
        if (w <= 0 || h <= 0) return Color.WHITE
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, a.left, a.top, w, h)
        val rr = IntArray(px.size); val gg = IntArray(px.size); val bb = IntArray(px.size)
        var n = 0
        for (y in 0 until h) for (x in 0 until w) {
            val gx = a.left + x; val gy = a.top + y
            if (gx >= r.left && gx < r.right && gy >= r.top && gy < r.bottom) continue
            val c = px[y * w + x]
            rr[n] = Color.red(c); gg[n] = Color.green(c); bb[n] = Color.blue(c); n++
        }
        if (n == 0) return Color.WHITE
        rr.sort(0, n); gg.sort(0, n); bb.sort(0, n)
        return Color.rgb(rr[n / 2], gg[n / 2], bb[n / 2])
    }

    /** Average of the strongly contrasting pixels inside the text = the real ink colour. */
    private fun ink(b: Bitmap, r: Rect, bg: Int): Int {
        val a = area(b, r, 0)
        val w = a.width(); val h = a.height()
        if (w <= 0 || h <= 0) return Color.BLACK
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, a.left, a.top, w, h)
        var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
        for (c in px) {
            val d = abs(Color.red(c) - Color.red(bg)) + abs(Color.green(c) - Color.green(bg)) + abs(Color.blue(c) - Color.blue(bg))
            if (d > 200) { sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c); n++ }
        }
        if (n < 4) {
            val l = Color.red(bg) * 0.3 + Color.green(bg) * 0.59 + Color.blue(bg) * 0.11
            return if (l > 140) Color.BLACK else Color.WHITE
        }
        return Color.rgb((sr / n).toInt(), (sg / n).toInt(), (sb / n).toInt())
    }

    /**
     * Builds the patch for one segment. The font size starts at the original line height and only shrinks
     * if the Arabic text would not fit in the original paragraph box, so it looks like the same document.
     */
    fun build(bmp: Bitmap, seg: Seg, text: String, sx: Float, sy: Float, ox: Float, oy: Float): Patch? {
        val box = seg.box
        val lines = seg.lines
        if (lines.isEmpty() || box.width() < 8) return null

        val erase = lines.map { r ->
            RectF((r.left - 2) * sx + ox, (r.top - 2) * sy + oy, (r.right + 2) * sx + ox, (r.bottom + 2) * sy + oy) to background(bmp, r)
        }
        val inkColor = ink(bmp, box, erase[0].second)
        val lineH = lines.map { it.height() }.sorted()[lines.size / 2] * sy
        val pitch = if (lines.size > 1) (lines.last().top - lines.first().top).toFloat() / (lines.size - 1) * sy else lineH * 1.3f
        val width = (box.width() * sx).toInt()
        // original box height plus the leading under the last line, so the Arabic can keep the original size
        val maxH = box.height() * sy + (pitch - lineH).coerceAtLeast(0f) + lineH * 0.05f
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = inkColor }

        fun make(s: Float): StaticLayout {
            paint.textSize = s
            val lh = paint.fontMetrics.let { it.descent - it.ascent }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setLineSpacing((pitch - lh).coerceAtLeast(0f), (pitch / lh).coerceIn(0.85f, 1f))
                .setIncludePad(false)
                .setJustificationMode(if (lines.size > 1) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
                .build()
        }

        var size = lineH
        var layout = make(size)
        while (layout.height > maxH && size > lineH * 0.55f) {
            size -= (size * 0.04f).coerceAtLeast(0.5f)
            layout = make(size)
        }
        return Patch(erase, layout, box.left * sx + ox, box.top * sy + oy - lineH * 0.1f)
    }
}
