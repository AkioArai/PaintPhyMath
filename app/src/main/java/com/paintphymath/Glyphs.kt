package com.paintphymath

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** Разбор строк пути SVG (все команды, относительные и абсолютные; дуги — без поворота осей). */
object SvgPath {
    private val TOKEN = Regex("[a-zA-Z]|-?\\d*\\.?\\d+")
    private val cache = HashMap<String, Path>()

    fun get(d: String): Path = cache.getOrPut(d) { parse(d) }

    private fun parse(d: String): Path {
        val t = TOKEN.findAll(d).map { it.value }.toList()
        val p = Path()
        var i = 0
        var c = 'M'
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        var kx = 0f; var ky = 0f; var prev = ' '
        fun n() = t[i++].toFloat()
        while (i < t.size) {
            if (t[i][0].isLetter()) c = t[i++][0]
            val rel = c.isLowerCase()
            val ox = if (rel) x else 0f; val oy = if (rel) y else 0f
            when (c.uppercaseChar()) {
                'M' -> { x = ox + n(); y = oy + n(); p.moveTo(x, y); sx = x; sy = y; c = if (rel) 'l' else 'L' }
                'L' -> { x = ox + n(); y = oy + n(); p.lineTo(x, y) }
                'H' -> { x = ox + n(); p.lineTo(x, y) }
                'V' -> { y = oy + n(); p.lineTo(x, y) }
                'C' -> { val a = ox + n(); val b = oy + n(); kx = ox + n(); ky = oy + n(); x = ox + n(); y = oy + n(); p.cubicTo(a, b, kx, ky, x, y) }
                'Q' -> { kx = ox + n(); ky = oy + n(); x = ox + n(); y = oy + n(); p.quadTo(kx, ky, x, y) }
                'T' -> { if (prev in "QT") { kx = 2 * x - kx; ky = 2 * y - ky } else { kx = x; ky = y }; x = ox + n(); y = oy + n(); p.quadTo(kx, ky, x, y) }
                'A' -> { val rx = n(); val ry = n(); n(); val large = n() != 0f; val sweep = n() != 0f; val ex = ox + n(); val ey = oy + n(); arc(p, x, y, ex, ey, rx, ry, large, sweep); x = ex; y = ey }
                'Z' -> { p.close(); x = sx; y = sy }
                else -> i++
            }
            prev = c.uppercaseChar()
        }
        return p
    }

    private fun arc(p: Path, x0: Float, y0: Float, x1: Float, y1: Float, rx0: Float, ry0: Float, large: Boolean, sweep: Boolean) {
        var rx = rx0.toDouble(); var ry = ry0.toDouble()
        val dx = (x0 - x1) / 2.0; val dy = (y0 - y1) / 2.0
        val l = dx * dx / (rx * rx) + dy * dy / (ry * ry)
        if (l == 0.0) return
        if (l > 1) { rx *= sqrt(l); ry *= sqrt(l) }
        val k = sqrt(max(0.0, (rx * rx * ry * ry - rx * rx * dy * dy - ry * ry * dx * dx) / (rx * rx * dy * dy + ry * ry * dx * dx))) * (if (large == sweep) -1 else 1)
        val cx1 = k * rx * dy / ry; val cy1 = -k * ry * dx / rx
        val cx = cx1 + (x0 + x1) / 2.0; val cy = cy1 + (y0 + y1) / 2.0
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val a = acos(((ux * vx + uy * vy) / (hypot(ux, uy) * hypot(vx, vy))).coerceIn(-1.0, 1.0))
            return Math.toDegrees(if (ux * vy - uy * vx < 0) -a else a)
        }
        val ax = (dx - cx1) / rx; val ay = (dy - cy1) / ry; val bx = (-dx - cx1) / rx; val by = (-dy - cy1) / ry
        val st = ang(1.0, 0.0, ax, ay)
        var sw = ang(ax, ay, bx, by)
        if (!sweep && sw > 0) sw -= 360.0 else if (sweep && sw < 0) sw += 360.0
        p.arcTo(RectF((cx - rx).toFloat(), (cy - ry).toFloat(), (cx + rx).toFloat(), (cy + ry).toFloat()), st.toFloat(), sw.toFloat().coerceIn(-359.9f, 359.9f), false)
    }
}

/** Линейный значок из пути SVG: сетка vw×vh рисуется в размере wDp×hDp по центру. */
class Glyph(ctx: Context, var d: String, var tint: Int, private val vw: Float = 24f, private val vh: Float = 24f, private val wDp: Float = 20f, private val stroke: Float = 1.8f) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    override fun onDraw(c: Canvas) {
        val k = wDp * resources.displayMetrics.density / vw
        p.color = tint; p.strokeWidth = stroke
        c.save()
        c.translate((width - vw * k) / 2, (height - vh * k) / 2); c.scale(k, k)
        c.drawPath(SvgPath.get(d), p)
        c.restore()
    }
}

class Mode(val id: String, val title: String, val d: String)

/** Инструменты верхней строки и режимы под ней. */
object Modes {
    val TOOLS = listOf(
        Mode("pen", "Ручка", "M4 20l1.5-5L16 4.5l3.5 3.5L9 18.5zM13.5 7l3.5 3.5"),
        Mode("marker", "Маркер (под записями)", "M8 13l7-9 5 4-7 9H9zM9 17l-3 3H3l4-5"),
        Mode("eraser", "Ластик", "M9 19l-5-5L14 4l6 6-9 9zM9 9l6 6M11 19h9"),
        Mode("select", "Выделение", "M8 4H5a1 1 0 0 0-1 1v3M16 4h3a1 1 0 0 1 1 1v3M8 20H5a1 1 0 0 1-1-1v-3M11 11l10 4-4.5 1.5L15 21z"),
        Mode("line", "Линейка", "M3 15L15 3l6 6L9 21zM7 11l2 2M10 8l3 3M13 5l2 2"),
        Mode("circle", "Окружность", "M12 4a8 8 0 1 0 .1 0M12 12l5.5-5.5"),
        Mode("shape", "Фигуры", "M4 20H14V11H4ZM14 3l7 11h-4M14 3l-4 8"),
        Mode("text", "Текст и формулы", "M5 7V4H19V7M12 4V20M9 20H15"),
    )
    val SUBJECTS = listOf("matan" to "Матан", "angem" to "Ангем", "phys" to "Физика")

    val MODES: Map<String, List<Mode>> = mapOf(
        "select" to listOf(
            Mode("lasso", "Лассо", "M32 8Q58 8 56 22T30 36Q6 36 8 22T32 8M22 36Q14 40 20 46"),
            Mode("frame", "Рамка", "M10 8H20M28 8H38M46 8H54V16M54 24V32M54 40H46M38 40H28M20 40H10V32M10 24V16M10 8V12"),
            Mode("all", "Всё", "M8 8H26V22H8ZM36 8H56V22H36ZM8 30H26V42H8ZM36 30H56V42H36Z"),
        ),
        "eraser" to listOf(
            Mode("obj", "Целиком", "M12 10H52V38H12ZM22 17L42 31M42 17L22 31"),
            Mode("part", "Частями", "M6 24H20M44 24H58M24 16H40V32H24Z"),
        ),
        "line" to listOf(
            Mode("seg", "Отрезок", "M10 38L54 10M10 38l.1 0M54 10l.1 0"),
            Mode("arrow", "Вектор", "M8 38L54 12M42 10L54 12L48 23"),
            Mode("ray", "Прямая", "M2 44L62 4M22 31l.1 0M42 17l.1 0"),
            Mode("dash", "Пунктир", "M8 38L18 32M26 26L36 20M44 15L54 9"),
            Mode("ruler", "Линейка", "M4 14H60V34H4ZM14 14V22M24 14V26M34 14V22M44 14V26M54 14V22"),
            Mode("prot", "Транспортир", "M6 38A26 26 0 0 1 58 38ZM32 38V28M14 20L19 24M50 20L45 24"),
            Mode("arr1", "Стрелка", "M8 24H56M44 14L56 24L44 34"),
        ),
        "circle" to listOf(
            Mode("c", "Центр", "M32 6a18 18 0 1 0 .1 0M32 24H50"),
            Mode("d", "Диаметр", "M32 6a18 18 0 1 0 .1 0M14 24H50"),
            Mode("e", "Эллипс", "M32 10C64 10 64 38 32 38C0 38 0 10 32 10"),
            Mode("arc", "Дуга", "M10 38A26 26 0 0 1 54 38"),
            Mode("p3", "3 точки", "M32 6a18 18 0 1 0 .1 0M14 24a2 2 0 1 0 .1 0M44 9a2 2 0 1 0 .1 0M42 38a2 2 0 1 0 .1 0"),
        ),
        "shape" to listOf(
            Mode("rect", "Прямоуг.", "M8 10H56V38H8Z"),
            Mode("sq", "Квадрат", "M16 8H48V40H16Z"),
            Mode("tri", "Треуг.", "M10 40H54L32 8Z"),
            Mode("rt", "Прямой", "M12 40H54L12 8ZM12 32H20V40"),
            Mode("par", "Паралл.", "M6 38H46L58 10H18Z"),
            Mode("rh", "Ромб", "M32 6L54 24L32 42L10 24Z"),
            Mode("tr", "Трапеция", "M6 38H58L46 10H18Z"),
            Mode("hex", "6-угольник", "M20 6H44L56 24L44 42H20L8 24Z"),
            Mode("more", "Все…", "M12 24a3 3 0 1 0 .1 0M32 24a3 3 0 1 0 .1 0M52 24a3 3 0 1 0 .1 0"),
        ),
        "text" to listOf(
            Mode("f", "Формула", "M10 40L16 12Q18 6 24 8M8 24H22M32 20L46 38M46 20L32 38"),
            Mode("t", "Текст", "M12 14V8H52V14M32 8V40M24 40H40"),
            Mode("given", "Дано", "M8 8H56M8 18H36M8 28H36M8 40H56M44 14V36"),
            Mode("abc", "Имена A, B", "M8 38L18 10L28 38M12 28H24M38 10V38H48Q56 38 56 31T48 24H38M48 24Q54 24 54 17T48 10H38"),
            Mode("note", "Заметка", "M10 6H54V30L42 42H10ZM54 30H42V42"),
            Mode("img", "Картинка", "M8 8H56V40H8ZM8 34L24 22L36 32L44 26L56 34M44 14a3 3 0 1 0 .1 0"),
        ),
        "matan" to listOf(
            Mode("graph", "График", "M6 40H60M14 46V4M18 10Q32 66 50 8"),
            Mode("tan", "Касательная", "M6 42H60M8 38Q30 36 50 6M20 44L56 10"),
            Mode("area", "Площадь", "M6 40H60M20 40V24Q34 4 50 18V40M28 40V16M36 40V13M44 40V14"),
            Mode("ser", "Ряд", "M8 42H58M14 42V10M24 42V22M34 42V29M44 42V34M54 42V37"),
            Mode("lim", "Предел", "M8 12V36H14M24 22V36M24 13V14M34 36V22M34 26Q40 18 44 26V36M44 26Q50 18 54 26V36"),
            Mode("int", "Интеграл", "M42 8Q34 2 33 14L31 34Q30 46 22 40"),
            Mode("field", "Поле y′", "M8 38L16 32M8 24H18M8 10L16 16M28 38L36 30M28 24L38 22M28 10L36 14M48 38L54 28M48 26L56 20M48 12H58"),
            Mode("tab", "Таблица", "M8 8H56V40H8ZM8 18H56M8 29H56M26 8V40"),
            Mode("ref", "Формулы", "M32 12Q22 4 8 8V40Q22 36 32 44Q42 36 56 40V8Q42 4 32 12V44"),
            Mode("kinds", "Другие…", "M12 24a3 3 0 1 0 .1 0M32 24a3 3 0 1 0 .1 0M52 24a3 3 0 1 0 .1 0"),
        ),
        "angem" to listOf(
            Mode("axes", "Оси", "M4 38H60M54 33L60 38L54 43M16 46V4M11 10L16 4L21 10"),
            Mode("pt", "Точка", "M22 30a3 3 0 1 0 .1 0M36 24L43 8L50 24M39 18H47"),
            Mode("arrow", "Вектор", "M8 38L54 12M42 10L54 12L48 23"),
            Mode("ang", "Угол", "M56 40H8L44 8M26 40A18 18 0 0 0 21 28"),
            Mode("mat", "Матрица", "M14 6H8V42H14M50 6H56V42H50M22 16H24M40 16H42M22 32H24M40 32H42"),
            Mode("sys", "Система", "M20 4Q12 4 14 14Q15 24 8 24Q15 24 14 34Q12 44 20 44M28 14H56M28 34H56"),
            Mode("det", "det, ранг", "M12 6V42M52 6V42M22 16H24M40 16H42M22 32H24M40 32H42"),
            Mode("map", "Отображ.", "M6 40H26V20H6ZM36 40H52L60 14H44ZM22 10Q32 2 40 8"),
            Mode("solid", "Тела 3D", "M8 18H40V42H8ZM8 18L22 6H54L40 18M54 6V30L40 42"),
        ),
        "phys" to listOf(
            Mode("block", "Брусок", "M14 14H50V38H14Z"),
            Mode("weight", "Груз", "M32 4V14M20 14H44V42H20Z"),
            Mode("ball", "Шар", "M32 8a16 16 0 1 0 .1 0"),
            Mode("str", "Нить", "M4 24H60M4 18V30M60 18V30"),
            Mode("pul", "Блок", "M32 2V12M32 12a12 12 0 1 0 .1 0M20 24V46M44 24V40"),
            Mode("spr", "Пружина", "M4 24H12L16 12L24 36L32 12L40 36L48 12L52 24H60"),
            Mode("inc", "Наклонная", "M6 40H58L58 10Z"),
            Mode("gr", "Земля", "M4 18H60M10 18L4 28M22 18L16 28M34 18L28 28M46 18L40 28M58 18L52 28"),
            Mode("ceil", "Потолок", "M4 30H60M10 20L4 30M22 20L16 30M34 20L28 30M46 20L40 30M58 20L52 30"),
            Mode("wall", "Стенка", "M40 4V44M40 10L30 18M40 22L30 30M40 34L30 42"),
            Mode("force", "Сила", "M8 38L54 12M42 10L54 12L48 23"),
            Mode("at", "Атвуд", "M12 3H52M32 3V10M32 10a7 7 0 1 0 .1 0M25 17V26M39 17V34M18 26H32V38H18ZM33 34H46V45H33Z"),
            Mode("el", "Цепи", "M4 12H20M20 6H44V18H20ZM44 12H60V38H36M28 38H4V12M28 32V44M36 28V48"),
            Mode("opt", "Оптика", "M32 4Q44 24 32 44Q20 24 32 4M2 24H62M8 12H32L56 40"),
            Mode("const", "Константы", "M10 14V34M22 14H34V24H22V34H34M46 14H56V34H46Z"),
            Mode("link", "Связь", "M4 16H22V32H4ZM42 16H60V32H42ZM22 24H38M33 19L38 24L33 29"),
            Mode("more", "Ещё…", "M12 24a3 3 0 1 0 .1 0M32 24a3 3 0 1 0 .1 0M52 24a3 3 0 1 0 .1 0"),
        ),
    )

    const val BACK = "M15 5l-7 7 7 7"
    const val UNDO = "M8 5L4 9l4 4M4 9h10a5 5 0 0 1 0 10H9"
    const val REDO = "M16 5l4 4-4 4M20 9H10a5 5 0 0 0 0 10h5"
    const val PAPER = "M5 3H19V21H5ZM5 9H19M5 15H19M12 3V21"
    const val PEN = "M4 20l1.5-5L16 4.5l3.5 3.5L9 18.5zM13 20h7"
    const val SAVE = "M12 4V15M7 10l5 5 5-5M4 20H20"
}
