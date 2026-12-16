package com.paintphymath

import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Нерастяжимая невесомая нить: соединяет несколько тел по порядку (брусок → блок → брусок …).
 * На блоках (колёсах) нить огибает обод по касательным. При перемещении тел нить следует за ними.
 */
class StringEl() : El() {
    override val type = "string"
    var ids = LongArray(0)
    /** Обозначение силы натяжения: если не пусто — у каждого тела рисуется стрелка T. */
    var tension = ""

    init { width = 1.8f; color = 0xFF1F2937.toInt() }

    override val movable get() = false

    private class Node(val e: El, val wheel: FloatArray?) {
        var inP = PointF(); var outP = PointF()
    }

    class Geom(val path: GPath, val pts: List<PointF>, val arrows: List<FloatArray>)

    private fun wheelOf(e: El): FloatArray? = when (e) {
        is StampEl -> e.wheelWorld()
        is CircleEl -> if (e.isCircle) floatArrayOf(e.cx, e.cy, e.rx) else null
        else -> null
    }

    private fun centerOf(n: Node, ctx: DrawCtx): PointF {
        n.wheel?.let { return PointF(it[0], it[1]) }
        val e = n.e
        if (e is PointEl) return PointF(e.x, e.y)
        val b = body(e, ctx)
        return PointF(b.centerX(), b.centerY())
    }

    private fun body(e: El, ctx: DrawCtx): RectF {
        if (e is StampEl && abs(e.rot) < 0.5f) return RectF(e.cx - e.w / 2, e.cy - e.h / 2, e.cx + e.w / 2, e.cy + e.h / 2)
        val b = RectF(e.bounds(ctx))
        if (e !is StampEl) b.inset(min(e.width / 2 + 1, b.width() / 3), min(e.width / 2 + 1, b.height() / 3))
        return b
    }

    /** Точка крепления нити к телу в направлении точки t. */
    private fun attach(e: El, t: PointF, ctx: DrawCtx): PointF {
        if (e is PointEl) return PointF(e.x, e.y)
        val r = body(e, ctx)
        if (e is StampEl && e.kind in Stamps.SURFACES) {
            // к опоре нить крепится по кратчайшему пути (перпендикулярно)
            return PointF(t.x.coerceIn(r.left, r.right), t.y.coerceIn(r.top, r.bottom)).let { p ->
                if (r.contains(t.x, t.y)) p else {
                    val horiz = r.width() >= r.height()
                    if (horiz) PointF(p.x, if (t.y < r.centerY()) r.top else r.bottom) else PointF(if (t.x < r.centerX()) r.left else r.right, p.y)
                }
            }
        }
        if (e is StampEl && e.kind == "weight") return PointF(e.cx, e.cy - e.h / 2)
        val cx = r.centerX(); val cy = r.centerY()
        val dx = t.x - cx; val dy = t.y - cy
        if (abs(dx) < 1e-3f && abs(dy) < 1e-3f) return PointF(cx, cy)
        if (e is CircleEl || (e is StampEl && e.kind == "ball")) {
            val rr = min(r.width(), r.height()) / 2; val l = hypot(dx, dy)
            return PointF(cx + dx / l * rr, cy + dy / l * rr)
        }
        val hw = r.width() / 2; val hh = r.height() / 2
        val k = min(if (dx != 0f) hw / abs(dx) else Float.MAX_VALUE, if (dy != 0f) hh / abs(dy) else Float.MAX_VALUE)
        return PointF(cx + dx * k, cy + dy * k)
    }

    /** Касательная из точки P к окружности (C, r); side — с какой стороны от нити остаётся блок. */
    private fun tangent(p: PointF, w: FloatArray, side: Float): PointF {
        val cx = w[0]; val cy = w[1]; val r = w[2]
        val dx = cx - p.x; val dy = cy - p.y
        val d = hypot(dx, dy)
        if (d <= r + 0.5f) return PointF(cx - dx / max(d, 1e-3f) * r, cy - dy / max(d, 1e-3f) * r)
        val th = atan2(dy, dx)
        val a = asin(r / d)
        val ang = if (side >= 0) th - a else th + a
        val l = sqrt(d * d - r * r)
        return PointF(p.x + cos(ang) * l, p.y + sin(ang) * l)
    }

    fun geometry(ctx: DrawCtx): Geom? {
        val nodes = ids.toList().mapNotNull { id -> ctx.doc.find(id)?.let { Node(it, wheelOf(it)) } }
        if (nodes.size < 2) return null
        val n = nodes.size
        val centers = nodes.map { centerOf(it, ctx) }
        for (i in 0 until n) { nodes[i].inP = PointF(centers[i].x, centers[i].y); nodes[i].outP = PointF(centers[i].x, centers[i].y) }
        val sides = FloatArray(n) { 1f }
        repeat(4) {
            for (i in 0 until n) {
                val nd = nodes[i]
                val w = nd.wheel
                val prev = if (i > 0) nodes[i - 1].outP else null
                val next = if (i < n - 1) nodes[i + 1].inP else null
                if (w != null && prev != null && next != null) {
                    val c = PointF(w[0], w[1])
                    val cr = (c.x - prev.x) * (next.y - c.y) - (c.y - prev.y) * (next.x - c.x)
                    // на почти прямом участке нить идёт поверх блока
                    val side = if (abs(cr) < 1e-2f) sides[i] else sign(cr)
                    sides[i] = side
                    nd.inP = tangent(prev, w, side)
                    nd.outP = tangent(next, w, -side)
                } else if (w != null) {
                    val t = prev ?: next!!
                    val dx = t.x - w[0]; val dy = t.y - w[1]; val l = max(hypot(dx, dy), 1e-3f)
                    val p = PointF(w[0] + dx / l * w[2], w[1] + dy / l * w[2])
                    nd.inP = p; nd.outP = p
                } else {
                    nd.inP = if (prev != null) attach(nd.e, prev, ctx) else nd.inP
                    nd.outP = if (next != null) attach(nd.e, next, ctx) else nd.outP
                    if (prev == null) nd.inP = nd.outP
                    if (next == null) nd.outP = nd.inP
                }
            }
        }
        val path = GPath()
        val pts = ArrayList<PointF>()
        val arrows = ArrayList<FloatArray>()
        path.moveTo(nodes[0].outP.x, nodes[0].outP.y); pts.add(nodes[0].outP)
        for (i in 1 until n) {
            val nd = nodes[i]
            path.lineTo(nd.inP.x, nd.inP.y); pts.add(nd.inP)
            val w = nd.wheel
            if (w != null && i < n - 1) {
                val a0 = atan2((nd.inP.y - w[1]).toDouble(), (nd.inP.x - w[0]).toDouble())
                var a1 = atan2((nd.outP.y - w[1]).toDouble(), (nd.outP.x - w[0]).toDouble())
                if (sides[i] > 0) { while (a1 < a0) a1 += 2 * PI } else { while (a1 > a0) a1 -= 2 * PI }
                path.addArc(w[0], w[1], w[2], w[2], 0f, a0, a1, false)
                val steps = max(2, (abs(a1 - a0) / 0.3).toInt())
                for (k in 1..steps) { val a = a0 + (a1 - a0) * k / steps; pts.add(PointF(w[0] + (w[2] * cos(a)).toFloat(), w[1] + (w[2] * sin(a)).toFloat())) }
            } else if (i < n - 1 && (nd.inP.x != nd.outP.x || nd.inP.y != nd.outP.y)) {
                path.moveTo(nd.outP.x, nd.outP.y); pts.add(nd.outP)
            }
        }
        // стрелки натяжения: от каждого тела (не блока и не опоры) вдоль нити
        for (i in 0 until n) {
            val nd = nodes[i]
            if (nd.wheel != null) continue
            if (nd.e is StampEl && (nd.e as StampEl).kind in Stamps.SURFACES) continue
            if (i > 0) { val p = nodes[i - 1].outP; arrows.add(floatArrayOf(nd.inP.x, nd.inP.y, p.x, p.y)) }
            if (i < n - 1) { val p = nodes[i + 1].inP; arrows.add(floatArrayOf(nd.outP.x, nd.outP.y, p.x, p.y)) }
        }
        return Geom(path, pts, arrows)
    }

    override fun draw(g: Gfx, ctx: DrawCtx) {
        val geo = geometry(ctx) ?: return
        g.path(geo.path, color, width)
        if (tension.isNotBlank()) {
            val red = 0xFFDC2626.toInt()
            for (a in geo.arrows) {
                val dx = a[2] - a[0]; val dy = a[3] - a[1]; val l = hypot(dx, dy)
                if (l < 4f) continue
                val len = min(46f, l * 0.6f)
                val x2 = a[0] + dx / l * len; val y2 = a[1] + dy / l * len
                g.line(a[0], a[1], x2, y2, red, 2.4f); arrowHead(g, a[0], a[1], x2, y2, red, 2.4f)
                label(g, "\\vec{$tension}", x2 + dy / l * 14 + dx / l * 6, y2 - dx / l * 14 + dy / l * 6, 15f, red)
            }
        }
    }

    override fun bounds(ctx: DrawCtx): RectF {
        val geo = geometry(ctx) ?: return RectF()
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (p in geo.pts) { l = min(l, p.x); t = min(t, p.y); r = max(r, p.x); b = max(b, p.y) }
        val pad = if (tension.isNotBlank()) 50f else 4f
        return RectF(l - pad, t - pad, r + pad, b + pad)
    }

    override fun hit(x: Float, y: Float, tol: Float, ctx: DrawCtx): Boolean {
        val geo = geometry(ctx) ?: return false
        val p = geo.pts
        for (i in 1 until p.size) if (Geo.segDist(x, y, p[i - 1].x, p[i - 1].y, p[i].x, p[i].y) <= tol + width) return true
        return false
    }

    override fun transform(m: Matrix) {}

    override fun write(o: JSONObject) {
        val a = JSONArray(); for (id in ids) a.put(id)
        o.put("ids", a); o.put("T", tension)
    }

    override fun read(o: JSONObject) {
        val a = o.optJSONArray("ids")
        ids = if (a == null) LongArray(0) else LongArray(a.length()) { a.optLong(it) }
        tension = o.optString("T", "")
    }
}
