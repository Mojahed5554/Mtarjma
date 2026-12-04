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
    private val list = ArrayList<Patch>()
    private val fill = Paint()

    fun add(p: Patch) { list.add(p); invalidate() }
    fun clear() { list.clear(); invalidate() }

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

/** A piece of text to translate: its words, the box around it and one box per original line. */
class Seg(val text: String, val box: Rect, val lines: List<Rect>)

object Segments {
    /**
     * One segment per paragraph. A line with a very wide gap inside it (a sentence next to a formula, or a table
     * column) is cut at the gap. The normal stretched spaces of justified text are not cut.
     */
    fun of(t: Text, imgW: Int): List<Seg> {
        val out = ArrayList<Seg>()
        for (b in t.textBlocks) {
            val lines = b.lines.map { elements(it, imgW) }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines.any { runs(it).size > 1 }) {
                for (l in lines) for (r in runs(l)) {
                    val u = union(r)
                    out.add(Seg(r.joinToString(" ") { it.text }, u, listOf(u)))
                }
            } else {
                val boxes = lines.map { union(it) }
                val all = Rect(boxes[0])
                boxes.forEach { all.union(it) }
                out.add(Seg(lines.joinToString("\n") { l -> l.joinToString(" ") { it.text } }, all, boxes))
            }
        }
        return out
    }

    private fun elements(l: Text.Line, imgW: Int): List<Text.Element> {
        var e = l.elements.filter { it.boundingBox != null }.sortedBy { it.boundingBox!!.left }
        while (e.size > 1 && margin(e[0], imgW)) e = e.drop(1)
        return e
    }

    /** A line number in the page margin, or a bullet glyph, is not part of the sentence. */
    private fun margin(a: Text.Element, imgW: Int): Boolean {
        val s = a.text
        if (s.isEmpty()) return false
        val number = s.length <= 3 && s.all { it.isDigit() } && a.boundingBox!!.left < imgW * 0.045f
        val c = s[0]
        val bullet = s.length == 1 && (c == 'o' || c == 'O' || c == '*' || c == '-' ||
            c.code in 0x2022..0x2023 || c.code in 0x25A0..0x25FF || c.code in 0x2610..0x2612)
        return number || bullet
    }

    private fun runs(l: List<Text.Element>): List<List<Text.Element>> {
        val h = l.maxOf { it.boundingBox!!.height() }
        val res = ArrayList<MutableList<Text.Element>>()
        res.add(mutableListOf(l[0]))
        for (i in 1 until l.size) {
            val gap = l[i].boundingBox!!.left - l[i - 1].boundingBox!!.right
            if (gap > h * 3.5f) res.add(mutableListOf(l[i])) else res.last().add(l[i])
        }
        return res
    }

    private fun union(l: List<Text.Element>): Rect {
        val u = Rect(l[0].boundingBox!!)
        for (e in l) u.union(e.boundingBox!!)
        return u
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

    // The OCR box runs from the highest to the lowest ink, so its height depends on which letters the line contains.
    // These two functions turn it back into a font size and a baseline, so every line of a slide gets the same size.
    private fun factor(s: String): Float {
        val desc = s.any { it in "gjpqy" }
        val asc = s.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt" }
        return when { asc && desc -> 0.92f; asc -> 0.70f; desc -> 0.68f; else -> 0.46f }
    }

    private fun baseline(s: String): Float {
        val desc = s.any { it in "gjpqy" }
        val asc = s.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt" }
        return when { asc && desc -> 0.76f; asc -> 1f; desc -> 0.68f; else -> 1f }
    }

    /**
     * Builds the patch for one segment. The Arabic starts at the original font size, lines are as far apart as in
     * the original, and the size only shrinks if the Arabic needs more lines than the original had.
     */
    fun build(bmp: Bitmap, seg: Seg, text: String, sx: Float, sy: Float, ox: Float, oy: Float): Patch? {
        val box = seg.box
        val lines = seg.lines
        if (lines.isEmpty() || box.width() < 8) return null
        val n = lines.size

        val erase = lines.map { r ->
            RectF((r.left - 3) * sx + ox, (r.top - 2) * sy + oy, (r.right + 3) * sx + ox, (r.bottom + 2) * sy + oy) to background(bmp, r)
        }
        val inkColor = ink(bmp, box, erase[0].second)
        val tallest = lines.maxOf { it.height() } * sy
        val fs = (tallest / factor(seg.text)).coerceAtMost(tallest * 1.5f)
        val pitch = if (n > 1) (lines.last().top - lines.first().top).toFloat() / (n - 1) * sy else fs * 1.25f
        val width = (box.width() * sx).toInt()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = inkColor }

        fun make(s: Float): StaticLayout {
            paint.textSize = s
            val lh = paint.fontMetrics.let { it.descent - it.ascent }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setLineSpacing(pitch - lh, 1f)
                .setIncludePad(false)
                .setJustificationMode(if (n > 1) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
                .build()
        }

        var size = fs
        var layout = make(size)
        while (layout.lineCount > n && size > fs * 0.6f) {
            size -= (size * 0.04f).coerceAtLeast(0.5f)
            layout = make(size)
        }
        val y = box.top * sy + oy + lines.first().height() * sy * baseline(seg.text) - layout.getLineBaseline(0)
        return Patch(erase, layout, box.left * sx + ox, y)
    }
}
