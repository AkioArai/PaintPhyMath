package com.paintphymath

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Распознавание нарисованных от руки фигур (задержка пера в конце штриха). */
object Recognizer {
    /**
     * Распознавание: прямая; замкнутый штрих — сравниваем, что лучше описывает точки:
     * эллипс (через главные оси) или треугольник/четырёхугольник. Округлое → ровная окружность.
     */
    fun recognize(s: StrokeEl, scale: Float): El? {
        val n = s.n
        var len = 0f
        for (i in 1 until n) len += Geo.dist(s.x(i - 1), s.y(i - 1), s.x(i), s.y(i))
        if (len * scale < 40f) return null
        val c = s.color; val w = max(1.5f, s.width * 0.8f)
        // равномерная передискретизация по длине
        val m = 72
        val xs = FloatArray(m); val ys = FloatArray(m)
        run {
            var acc = 0f; var k = 0; val step = len / (m - 1)
            xs[0] = s.x(0); ys[0] = s.y(0); k = 1
            var target = step
            for (i in 1 until n) {
                val ax = s.x(i - 1); val ay = s.y(i - 1); val bx = s.x(i); val by = s.y(i)
                val sl = Geo.dist(ax, ay, bx, by)
                while (k < m && acc + sl >= target) {
                    val f = if (sl < 1e-6f) 0f else (target - acc) / sl
                    xs[k] = ax + (bx - ax) * f; ys[k] = ay + (by - ay) * f
                    k++; target += step
                }
                acc += sl
            }
            while (k < m) { xs[k] = s.x(n - 1); ys[k] = s.y(n - 1); k++ }
        }
        var minX = xs[0]; var maxX = xs[0]; var minY = ys[0]; var maxY = ys[0]
        for (i in 0 until m) { minX = min(minX, xs[i]); maxX = max(maxX, xs[i]); minY = min(minY, ys[i]); maxY = max(maxY, ys[i]) }
        val diag = hypot(maxX - minX, maxY - minY)
        val endGap = Geo.dist(xs[0], ys[0], xs[m - 1], ys[m - 1])

        if (endGap > 0.2f * len && endGap > 0.28f * diag) {
            // незамкнутый: только прямая
            if (endGap / len > 0.93f) return LineEl().also {
                it.x1 = s.x(0); it.y1 = s.y(0)
                val e = Geo.snapAngle(s.x(0), s.y(0), s.x(n - 1), s.y(n - 1)); it.x2 = e.x; it.y2 = e.y
                it.color = c; it.width = w
            }
            return null
        }
        // замкнутый — отбросим «хвост» перехлёста
        var cnt = m
        for (i in m / 2 until m) if (Geo.dist(xs[i], ys[i], xs[0], ys[0]) < diag * 0.06f) { cnt = i + 1; break }
        var cx = 0f; var cy = 0f
        for (i in 0 until cnt) { cx += xs[i]; cy += ys[i] }
        cx /= cnt; cy /= cnt
        var sxx = 0f; var syy = 0f; var sxy = 0f
        for (i in 0 until cnt) { val dx = xs[i] - cx; val dy = ys[i] - cy; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
        sxx /= cnt; syy /= cnt; sxy /= cnt
        val tr = sxx + syy; val det = sxx * syy - sxy * sxy
        val disc = sqrt(max(0f, tr * tr / 4 - det))
        val l1 = tr / 2 + disc; val l2 = max(tr / 2 - disc, 1e-3f)
        val ang = 0.5f * atan2(2 * sxy, sxx - syy)
        val ca = cos(ang); val sa = sin(ang)
        // полуоси — по размаху точек вдоль главных осей (точнее, чем по дисперсии)
        var u0 = Float.MAX_VALUE; var u1 = -Float.MAX_VALUE; var v0 = Float.MAX_VALUE; var v1 = -Float.MAX_VALUE
        for (i in 0 until cnt) {
            val dx = xs[i] - cx; val dy = ys[i] - cy
            val u = dx * ca + dy * sa; val v = -dx * sa + dy * ca
            u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v)
        }
        val a = max((u1 - u0) / 2 - s.width * 0.3f, 1f); val b = max((v1 - v0) / 2 - s.width * 0.3f, 1f)
        val um = (u0 + u1) / 2; val vm = (v0 + v1) / 2
        cx += um * ca - vm * sa; cy += um * sa + vm * ca
        var errE = 0f
        for (i in 0 until cnt) {
            val dx = xs[i] - cx; val dy = ys[i] - cy
            val u = dx * ca + dy * sa; val v = -dx * sa + dy * ca
            errE += abs(sqrt((u / a) * (u / a) + (v / b) * (v / b)) - 1f)
        }
        errE /= cnt
        // многоугольник: углы по RDP
        val px = xs.copyOf(cnt); val py = ys.copyOf(cnt)
        val keep = Geo.rdp(px, py, diag * 0.08f).toMutableList()
        if (keep.size >= 2 && Geo.dist(px[keep.first()], py[keep.first()], px[keep.last()], py[keep.last()]) < diag * 0.15f) keep.removeAt(keep.size - 1)
        val corners = keep.size
        var polyShape: PolyEl? = null
        if (corners in 3..4) {
            var errP = 0f
            for (i in 0 until cnt) {
                var best = Float.MAX_VALUE
                for (k in 0 until corners) {
                    val p0 = keep[k]; val p1 = keep[(k + 1) % corners]
                    best = min(best, Geo.segDist(px[i], py[i], px[p0], py[p0], px[p1], py[p1]))
                }
                errP += best
            }
            errP /= cnt * ((a + b) / 2)
            // все углы должны быть заметными (не сглаженными)
            var sharp = true
            for (k in 0 until corners) {
                val p0 = keep[(k + corners - 1) % corners]; val p1 = keep[k]; val p2 = keep[(k + 1) % corners]
                val v1x = px[p0] - px[p1]; val v1y = py[p0] - py[p1]; val v2x = px[p2] - px[p1]; val v2y = py[p2] - py[p1]
                val cosA = (v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y) + 1e-6f)
                if (cosA < -0.6f) sharp = false // угол > ~127° — это скорее кривая
            }
            if (sharp && errP < errE * 0.75f && errP < 0.09f) {
                var pts = FloatArray(corners * 2) { k -> if (k % 2 == 0) px[keep[k / 2]] else py[keep[k / 2]] }
                if (corners == 4) {
                    var aligned = true
                    for (k in 0 until 4) {
                        val aa = abs(Geo.angleDeg(pts[k * 2], pts[k * 2 + 1], pts[(k * 2 + 2) % 8], pts[(k * 2 + 3) % 8])) % 90f
                        if (aa > 12f && aa < 78f) aligned = false
                    }
                    if (aligned) pts = floatArrayOf(minX, minY, maxX, minY, maxX, maxY, minX, maxY)
                }
                polyShape = PolyEl().also { it.closed = true; it.color = c; it.width = w; it.pts = pts }
            }
        }
        if (polyShape != null) return polyShape
        if (errE > 0.2f) return null
        return CircleEl().also {
            it.cx = cx; it.cy = cy; it.color = c; it.width = w; it.showCenter = false
            if (b / a > 0.8f) { val r = (a + b) / 2; it.rx = r; it.ry = r }
            else {
                it.rx = a; it.ry = b
                // почти по осям — выравниваем
                val deg = Math.toDegrees(ang.toDouble())
                val sn = Math.round(deg / 90.0) * 90.0
                if (abs(deg - sn) < 10) { it.rot = 0f; if (abs(sn) == 90.0) { it.rx = b; it.ry = a } }
                else it.rot = ang
            }
        }
    }

}
