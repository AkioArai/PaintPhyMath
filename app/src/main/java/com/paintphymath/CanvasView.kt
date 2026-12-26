package com.paintphymath

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class Tool(val icon: String, val title: String) {
    PEN("pen", "Ручка"),
    PENCIL("pencil", "Карандаш"),
    MARKER("marker", "Маркер (фон)"),
    ERASER("eraser", "Ластик"),
    SELECT("select", "Выделение"),
    LINE("ruler", "Линейка"),
    CIRCLE("circle", "Окружности"),
    SHAPE("shapes", "Фигуры"),
    TEXT("text", "Текст, формулы, названия"),
    POINT("point", "Точка с именем"),
    ANGLE("angle", "Угол"),
    AXES("axes", "Оси координат"),
    LINK("link", "Связь / зависимость"),
    STAMP("stamp", "Тела, опоры, блоки, схемы"),
    STRING("string", "Нить: коснитесь тел по очереди"),
    LASER("laser", "Лазерная указка"),
    HAND("hand", "Перемещение"),
}

@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
class CanvasView(ctx: Context, val prefs: Prefs) : View(ctx) {

    interface Host {
        fun onStateChanged()
        fun requestText(x: Float, y: Float, existing: TextEl?)
        fun requestEdit(e: El)
        fun requestLinkLabel(link: LinkEl)
        fun toast(msg: String)
        fun onStylusDetected()
        fun onUiAction(action: Int)
        /** Рамка выделения на экране (для панели действий у предмета). */
        fun onSelectionRect(r: RectF?)
    }

    var host: Host? = null

    var doc: Doc = Doc()
        set(v) {
            field = v
            selection.clear()
            scale = v.viewScale.coerceIn(MIN_SCALE, MAX_SCALE); tx = v.viewTx; ty = v.viewTy
            cancelOp()
            invalidateCache()
        }

    val dctx get() = DrawCtx(doc)

    // ------------------------------------------------------------------ вид

    var scale = 1f; private set
    var tx = 0f; private set
    var ty = 0f; private set

    fun wx(sx: Float) = (sx - tx) / scale
    fun wy(sy: Float) = (sy - ty) / scale
    fun sx(wx: Float) = wx * scale + tx
    fun sy(wy: Float) = wy * scale + ty

    fun viewRectWorld() = RectF(wx(0f), wy(0f), wx(width.toFloat()), wy(height.toFloat()))

    private fun saveView() { doc.viewScale = scale; doc.viewTx = tx; doc.viewTy = ty }

    fun zoomAround(f: Float, cx: Float, cy: Float) {
        val ns = (scale * f).coerceIn(MIN_SCALE, MAX_SCALE)
        val wxp = wx(cx); val wyp = wy(cy)
        scale = ns
        tx = cx - wxp * ns; ty = cy - wyp * ns
        saveView()
        invalidateCache()
        host?.onStateChanged()
    }

    fun resetZoom() = zoomAround(1f / scale, width / 2f, height / 2f)

    /** Сколько места сверху занимают панели. */
    var insetTop = 0f

    fun fitAll(only: Collection<El>? = null) {
        val r = doc.contentBounds(dctx, only)
        if (r == null || width == 0) { scale = 1f; tx = width / 2f; ty = height / 2f; saveView(); invalidateCache(); return }
        r.inset(-40f, -40f)
        val h = max(height - insetTop, height * 0.4f)
        val s = min(width / r.width(), h / r.height()).coerceIn(MIN_SCALE, 3f)
        scale = s
        tx = width / 2f - r.centerX() * s
        ty = height - h / 2f - r.centerY() * s
        saveView()
        invalidateCache()
        host?.onStateChanged()
    }

    fun centerWorld() = PointF(wx(width / 2f), wy(height / 2f))

    // ------------------------------------------------------------------ инструменты и их настройки

    var tool = Tool.PEN
        set(v) {
            if (field != v) { cancelOp(); if (v != Tool.SELECT) clearSelection(); prevTool = field }
            field = v
            host?.onStateChanged()
            invalidate()
        }
    var prevTool = Tool.PEN
    var tempTool: Tool? = null
        set(v) { if (field != v) cancelOp(); field = v; host?.onStateChanged(); invalidate() }
    private var eraserTip = false
    val activeTool get() = if (eraserTip) Tool.ERASER else tempTool ?: tool

    private val colors = HashMap<Tool, Int>()
    private val widths = HashMap<Tool, Float>()

    fun colorOf(t: Tool): Int = colors.getOrPut(t) { prefs.penColor(t.name, defaultColor(t)) }
    fun setColor(t: Tool, c: Int) { colors[t] = c; prefs.setPenColor(t.name, c); host?.onStateChanged() }
    fun widthOf(t: Tool): Float = widths.getOrPut(t) { prefs.penWidth(t.name, defaultWidth(t)) }
    fun setWidth(t: Tool, w: Float) { widths[t] = w; prefs.setPenWidth(t.name, w); host?.onStateChanged() }

    private fun defaultColor(t: Tool) = when (t) {
        Tool.MARKER -> 0xFFFFEB9C.toInt()
        Tool.LASER -> Color.rgb(239, 68, 68)
        Tool.AXES -> Color.rgb(40, 40, 52)
        else -> if (Paper.isDark(doc.paperColor)) Color.WHITE else Color.rgb(29, 27, 58)
    }

    private fun defaultWidth(t: Tool) = when (t) {
        Tool.PEN -> 3.2f; Tool.PENCIL -> 2f; Tool.MARKER -> 22f; Tool.ERASER -> 28f
        Tool.LINE, Tool.CIRCLE, Tool.SHAPE, Tool.ANGLE -> 2.4f
        Tool.LINK -> 2f; Tool.STAMP -> 2.4f; Tool.POINT -> 3f
        else -> 2.5f
    }

    /** 0 отрезок, 1 стрелка, 2 вектор, 3 пунктир, 4 прямая, 5 двусторонняя стрелка, 6 сила (стрелка с именем F₁, F₂…) */
    var lineMode = 0
    /** 0 центр+радиус, 1 по диаметру, 2 эллипс, 3 по трём точкам, 4 дуга */
    var circleMode = 0
    var circleShowRadius = false
    /** 0 прямоугольник, 1 квадрат, 2 треугольник, 3 прямоугольный треугольник, 4 параллелограмм, 5 трапеция, 6 многоугольник, 7 правильный шестиугольник */
    var shapeMode = 0
    var shapeFill = false
    /** 0 — целиком, 1 — частично */
    var eraserMode = 0
    /** 0 — лассо, 1 — рамка */
    var selectMode = 0
    var linkStyle = 0
    /** Текст: 0 формула, 1 текст, 2 «Дано», 3 имена A, B…, 4 заметка */
    var textMode = 0
    private val arcTrace = ArrayList<PointF>()
    var stampKind = "block"
    /** Звенья нити, которую сейчас тянем. */
    val stringChain = ArrayList<Long>()
    var stringTension = ""

    var rulerVisible = false
        set(v) { field = v; if (v && rcx == 0f) { rcx = width / 2f; rcy = height / 2f; rAng = -0.35f }; invalidate(); host?.onStateChanged() }
    private var rcx = 0f
    private var rcy = 0f
    private var rAng = 0f
    private val rThick get() = 96f * resources.displayMetrics.density / 2.2f + 48f
    private val rLen get() = max(width, height) * 0.9f

    val pxPerCm get() = resources.displayMetrics.xdpi / 2.54f

    var protractorVisible = false
        set(v) { field = v; if (v && pcx == 0f) { pcx = width / 2f; pcy = height * 0.62f; pAng = 0f }; invalidate(); host?.onStateChanged() }
    private var pcx = 0f
    private var pcy = 0f
    private var pAng = 0f
    private val pR get() = min(width, height) * 0.3f
    private var rulerTarget = 4
    private var arcStartAng = 0.0

    val selection = ArrayList<El>()

    fun clearSelection() {
        if (selection.isEmpty()) return
        selection.clear()
        host?.onStateChanged()
        invalidate()
    }

    fun select(list: Collection<El>) {
        selection.clear(); selection.addAll(list)
        if (tool != Tool.SELECT) { prevTool = tool; tool = Tool.SELECT }
        host?.onStateChanged(); invalidate()
    }

    // ------------------------------------------------------------------ кэш отрисовки

    private var markerBmp: Bitmap? = null
    private var mainBmp: Bitmap? = null
    private var cacheValid = false
    private var cScale = 1f
    private var cTx = 0f
    private var cTy = 0f
    private var lastRenderMs = 0L
    private val liveIds = HashSet<Long>()
    private var navigating = false

    fun invalidateCache() { cacheValid = false; invalidate() }

    // «призрак» — элемент, который сейчас редактируется в панели формул и рисуется вживую
    private var ghost: El? = null
    private var ghostHide: Long? = null
    private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFF2E2A8C.toInt(); strokeWidth = 1.5f
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f, 6f), 0f)
    }
    fun setGhost(e: El, hide: Long?) { ghost = e; ghostHide = hide; invalidateCache() }
    fun clearGhost() { ghost = null; ghostHide = null; invalidateCache() }
    /** Сдвигает вид, чтобы точка (x, y) оказалась в верхней трети экрана — над панелью и клавиатурой. */
    fun ensureVisible(x: Float, y: Float) {
        if (width == 0) return
        val sx0 = tx + x * scale; val sy0 = ty + y * scale
        val okX = sx0 > width * 0.08f && sx0 < width * 0.7f
        val okY = sy0 > height * 0.1f && sy0 < height * 0.38f
        if (okX && okY) return
        if (!okX) tx = width * 0.2f - x * scale
        if (!okY) ty = height * 0.22f - y * scale
        saveView(); invalidateCache()
    }

    // живой штрих рисуется инкрементально: каждый новый сегмент — один вызов drawLine
    private var liveBmp: Bitmap? = null
    private var liveCanvas: Canvas? = null
    private var liveDrawn = 0
    private var liveScale = 0f
    private var liveTx = 0f
    private var liveTy = 0f
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val liveComp = Paint(Paint.FILTER_BITMAP_FLAG)

    private fun liveReset() {
        val w = max(1, width); val h = max(1, height)
        if (liveBmp?.width != w || liveBmp?.height != h) {
            liveBmp?.recycle()
            liveBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            liveCanvas = Canvas(liveBmp!!)
        }
        liveBmp!!.eraseColor(0)
        liveDrawn = 0; liveScale = scale; liveTx = tx; liveTy = ty
    }

    private fun liveFlush(s: StrokeEl) {
        if (liveBmp == null || liveScale != scale || liveTx != tx || liveTy != ty) liveReset()
        val c = liveCanvas ?: return
        livePaint.color = s.color or 0xFF000000.toInt()
        if (s.n == 1 && liveDrawn == 0) {
            livePaint.style = Paint.Style.FILL
            c.drawCircle(sx(s.x(0)), sy(s.y(0)), max(if (s.kind == 2) s.width / 2 else s.radius(0), 0.6f) * scale, livePaint)
            livePaint.style = Paint.Style.STROKE
        }
        for (i in max(1, liveDrawn) until s.n) {
            val w = if (s.kind == 2) s.width else s.radius(i - 1) + s.radius(i)
            livePaint.strokeWidth = max(w * scale, 1f)
            c.drawLine(sx(s.x(i - 1)), sy(s.y(i - 1)), sx(s.x(i)), sy(s.y(i)), livePaint)
        }
        liveDrawn = s.n
    }

    /** Новый элемент дорисовывается поверх готового кэша — без полной перерисовки листа. */
    private fun commitAppend(e: El) {
        val simple = e is StrokeEl || e is LineEl || e is CircleEl || e is PolyEl
        if (simple && cacheValid && cScale == scale && cTx == tx && cTy == ty && liveIds.isEmpty() && doc.els.lastOrNull() === e) {
            val bmp = (if (e.layer == 0) markerBmp else mainBmp)
            if (bmp != null) {
                val c = Canvas(bmp)
                c.translate(tx, ty); c.scale(scale, scale)
                try { e.draw(CanvasGfx(c, scale), dctx) } catch (t: Throwable) {}
                selection.retainAll { s -> doc.els.any { it === s } }
                invalidate()
                host?.onStateChanged()
                return
            }
        }
        contentChanged()
    }

    /** Вызывается после любого изменения документа. */
    fun contentChanged() {
        selection.retainAll { s -> doc.els.any { it === s } }
        // после undo объекты пересоздаются — обновим выделение по id
        invalidateCache()
        host?.onStateChanged()
    }

    private fun ensureBitmaps() {
        val w = max(1, width); val h = max(1, height)
        if (mainBmp?.width != w || mainBmp?.height != h) {
            mainBmp?.recycle(); markerBmp?.recycle()
            mainBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            markerBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cacheValid = false
        }
    }

    private fun visibleEls(): List<El> {
        val vr = viewRectWorld()
        vr.inset(-20f / scale, -20f / scale)
        val ctx = dctx
        return doc.els.filter { e ->
            if (e.id in liveIds || e.id == ghostHide) false
            else {
                val b = try { e.bounds(ctx) } catch (t: Throwable) { RectF() }
                RectF.intersects(b, vr) || (b.width() == 0f && b.height() == 0f)
            }
        }
    }

    private fun renderCache() {
        ensureBitmaps()
        val t0 = SystemClock.uptimeMillis()
        val mb = markerBmp!!; val bb = mainBmp!!
        mb.eraseColor(0); bb.eraseColor(0)
        val vis = visibleEls()
        for ((bmp, layer) in listOf(mb to 0, bb to 1)) {
            val c = Canvas(bmp)
            c.translate(tx, ty); c.scale(scale, scale)
            Exporter.render(doc, CanvasGfx(c, scale), vis, emptySet(), layer)
        }
        cScale = scale; cTx = tx; cTy = ty
        cacheValid = true
        lastRenderMs = SystemClock.uptimeMillis() - t0
    }

    // ------------------------------------------------------------------ состояние операций

    private var preview: El? = null
    private var curStroke: StrokeEl? = null
    private var hud: String? = null
    private var hudX = 0f
    private var hudY = 0f
    private var snapMark: PointF? = null
    private var dragStart = PointF()
    private var dragCur = PointF()
    private val taps = ArrayList<PointF>()
    private var opTx: Doc.Tx? = null
    private var lastW = PointF()
    private var smooth = PointF()
    private var rulerLock = 0
    private var recognized: El? = null
    private var stillPos = PointF()
    private val handler = Handler(Looper.getMainLooper())

    // выделение
    private val lasso = ArrayList<PointF>()
    private var selOp = 0 // 0 нет, 1 лассо/рамка, 2 перенос, 3 масштаб, 4 поворот
    private var selAnchor = PointF()
    private var selCenter = PointF()
    private var lastTapTime = 0L
    private var lastTapPos = PointF()

    // связь
    private var linkFrom: El? = null

    // лазер
    private class LaserPt(val x: Float, val y: Float, val t: Long)
    private val laser = ArrayList<LaserPt>()

    // наведение пера
    private var hovering = false
    private var hoverX = 0f
    private var hoverY = 0f

    // кнопка пера
    val buttons = ButtonGestures(object : ButtonGestures.Listener {
        override fun onClicks(count: Int) {
            val a = when (count) { 1 -> prefs.btnSingle; 2 -> prefs.btnDouble; else -> prefs.btnTriple }
            performAction(a, false)
        }
        override fun onHoldStart() = performAction(prefs.btnHold, true)
        override fun onHoldEnd() {
            when (prefs.btnHold) {
                Prefs.A_TEMP_ERASER, Prefs.A_TEMP_SELECT, Prefs.A_TEMP_PAN, Prefs.A_LASER, Prefs.A_TEMP_MARKER -> {
                    if (penId != -1) toolUp(lastW.x, lastW.y)
                    tempTool = null
                    penId = -1
                }
            }
        }
    })
    private var lastButtons = 0

    private val colorCycle = intArrayOf(
        0xFF1D1B3A.toInt(), 0xFF2E2A8C.toInt(), 0xFFC2410C.toInt(), 0xFF15803D.toInt(), 0xFF0369A1.toInt(), 0xFFA16207.toInt()
    )

    fun performAction(a: Int, hold: Boolean) {
        when (a) {
            Prefs.A_NONE -> {}
            Prefs.A_ERASER_TOGGLE -> tool = if (tool == Tool.ERASER) prevTool.takeIf { it != Tool.ERASER } ?: Tool.PEN else Tool.ERASER
            Prefs.A_SELECT_TOGGLE -> tool = if (tool == Tool.SELECT) prevTool.takeIf { it != Tool.SELECT } ?: Tool.PEN else Tool.SELECT
            Prefs.A_MARKER_TOGGLE -> tool = if (tool == Tool.MARKER) prevTool.takeIf { it != Tool.MARKER } ?: Tool.PEN else Tool.MARKER
            Prefs.A_PREV_TOOL -> tool = prevTool
            Prefs.A_UNDO -> undo()
            Prefs.A_REDO -> redo()
            Prefs.A_NEXT_COLOR -> {
                val t = if (tool in listOf(Tool.ERASER, Tool.SELECT, Tool.HAND)) Tool.PEN else tool
                val cur = colorOf(t)
                val i = colorCycle.indexOf(cur)
                setColor(t, colorCycle[(i + 1) % colorCycle.size])
                host?.toast("Цвет изменён")
            }
            Prefs.A_RULER -> rulerVisible = !rulerVisible
            Prefs.A_LASER -> if (hold) tempTool = Tool.LASER else tool = if (tool == Tool.LASER) prevTool else Tool.LASER
            Prefs.A_TEMP_ERASER -> if (hold) tempTool = Tool.ERASER else tool = if (tool == Tool.ERASER) prevTool else Tool.ERASER
            Prefs.A_TEMP_SELECT -> if (hold) tempTool = Tool.SELECT else tool = if (tool == Tool.SELECT) prevTool else Tool.SELECT
            Prefs.A_TEMP_MARKER -> if (hold) tempTool = Tool.MARKER else tool = if (tool == Tool.MARKER) prevTool else Tool.MARKER
            Prefs.A_TEMP_PAN -> if (hold) tempTool = Tool.HAND else tool = if (tool == Tool.HAND) prevTool else Tool.HAND
            Prefs.A_FIT -> fitAll()
            Prefs.A_PROTRACTOR -> protractorVisible = !protractorVisible
            Prefs.A_PASTE -> paste()
            Prefs.A_LOCK -> {
                prefs.canvasLock = !prefs.canvasLock
                host?.toast(if (prefs.canvasLock) "Лист заблокирован от касаний рукой" else "Лист снова двигается пальцами")
                host?.onStateChanged()
            }
            else -> host?.onUiAction(a)
        }
        if (a != Prefs.A_NONE) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun undo() {
        cancelOp()
        if (doc.undo()) { selection.clear(); contentChanged() } else host?.toast("Нечего отменять")
    }

    fun redo() {
        cancelOp()
        if (doc.redo()) { selection.clear(); contentChanged() } else host?.toast("Нечего повторять")
    }

    // ------------------------------------------------------------------ отрисовка

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val uiStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val uiFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val uiText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f * resources.displayMetrics.density }
    private val dashEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    private val screenGfx = CanvasGfx(Canvas())
    private val accent = Color.rgb(46, 42, 140)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw == 0 && doc.viewTx == 0f && doc.viewTy == 0f) { tx = w / 2f; ty = h / 2f; saveView() }
        if (rcx == 0f) { rcx = w / 2f; rcy = h / 2f }
        invalidateCache()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(doc.paperColor)
        // разлиновка
        canvas.save()
        canvas.translate(tx, ty); canvas.scale(scale, scale)
        screenGfx.canvas = canvas; screenGfx.zoom = scale
        Paper.draw(screenGfx, doc.paper, doc.paperColor, viewRectWorld(), scale)
        canvas.restore()

        val useStale = navigating && cacheValid && lastRenderMs > 14
        if (!useStale && (!cacheValid || cScale != scale || cTx != tx || cTy != ty)) renderCache()
        val m = Matrix()
        if (useStale) {
            val s = scale / cScale
            m.setScale(s, s)
            m.postTranslate(tx - cTx * s, ty - cTy * s)
        }
        canvas.drawBitmap(markerBmp!!, m, paint)
        drawLive(canvas, 0)
        canvas.drawBitmap(mainBmp!!, m, paint)
        drawLive(canvas, 1)
        drawWorldOverlays(canvas)
        drawScreenOverlays(canvas)
        val sr = selRectScreen()
        if (sr != lastSelRect) { lastSelRect = sr; post { host?.onSelectionRect(sr) } }
    }

    private fun drawLive(canvas: Canvas, layer: Int) {
        canvas.save()
        canvas.translate(tx, ty); canvas.scale(scale, scale)
        val g = CanvasGfx(canvas, scale)
        val ctx = dctx
        if (liveIds.isNotEmpty()) for (e in doc.els) if (e.id in liveIds && e.layer == layer) try { e.draw(g, ctx) } catch (t: Throwable) {}
        val p = preview
        val cs = curStroke
        if (p != null && p === cs && p.layer == layer) {
            canvas.restore()
            liveFlush(cs)
            val k = when (cs.kind) { 2 -> 0.38f; 1 -> 0.82f; else -> 1f }
            liveComp.alpha = (Color.alpha(cs.color) * k).roundToInt().coerceIn(0, 255)
            canvas.drawBitmap(liveBmp!!, 0f, 0f, liveComp)
            return
        }
        if (p != null && p.layer == layer) try { p.draw(g, ctx) } catch (t: Throwable) {}
        canvas.restore()
    }

    private fun selBounds(): RectF? {
        if (selection.isEmpty()) return null
        return doc.contentBounds(dctx, selection)
    }

    private fun drawWorldOverlays(canvas: Canvas) {
        val d = resources.displayMetrics.density
        ghost?.let { gh ->
            canvas.save(); canvas.translate(tx, ty); canvas.scale(scale, scale)
            try { gh.draw(CanvasGfx(canvas, scale), dctx) } catch (t: Throwable) {}
            canvas.restore()
            val b = try { gh.bounds(dctx) } catch (t: Throwable) { null }
            if (b != null) canvas.drawRoundRect(sx(b.left) - 8f, sy(b.top) - 6f, sx(b.right) + 8f, sy(b.bottom) + 6f, 10f, 10f, ghostPaint)
        }
        // выделение
        val sb = selBounds()
        if (sb != null) {
            val r = RectF(sx(sb.left), sy(sb.top), sx(sb.right), sy(sb.bottom))
            r.inset(-6f, -6f)
            uiFill.color = Color.argb(18, 46, 42, 140)
            canvas.drawRoundRect(r, 8f, 8f, uiFill)
            uiStroke.color = accent; uiStroke.strokeWidth = 1.6f * d; uiStroke.pathEffect = dashEffect
            canvas.drawRoundRect(r, 8f, 8f, uiStroke)
            uiStroke.pathEffect = null
            val hr = 7f * d
            for ((hx, hy) in listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom)) {
                uiFill.color = Color.WHITE; canvas.drawCircle(hx, hy, hr, uiFill)
                canvas.drawCircle(hx, hy, hr, uiStroke)
            }
            val rx = r.centerX(); val ry = r.top - 34f * d
            canvas.drawLine(rx, r.top, rx, ry, uiStroke)
            uiFill.color = accent; canvas.drawCircle(rx, ry, hr + 2, uiFill)
            Icons.draw(canvas, "rotate", rx, ry, hr * 1.7f, Color.WHITE)
        }
        // ручки вершин
        handleTarget()?.let { e ->
            val hs = editHandles(e)
            for (h in hs) {
                uiFill.color = Color.WHITE; canvas.drawCircle(sx(h.x), sy(h.y), 7.5f * d, uiFill)
                uiStroke.color = accent; uiStroke.strokeWidth = 2.2f * d; canvas.drawCircle(sx(h.x), sy(h.y), 7.5f * d, uiStroke)
            }
        }
        // лассо
        if (lasso.size > 1) {
            val p = Path()
            if (selectMode == 1 && selOp == 1) {
                val a = lasso.first(); val b = lasso.last()
                p.addRect(min(sx(a.x), sx(b.x)), min(sy(a.y), sy(b.y)), max(sx(a.x), sx(b.x)), max(sy(a.y), sy(b.y)), Path.Direction.CW)
            } else {
                p.moveTo(sx(lasso[0].x), sy(lasso[0].y))
                for (pt in lasso) p.lineTo(sx(pt.x), sy(pt.y))
            }
            uiFill.color = Color.argb(22, 46, 42, 140); canvas.drawPath(p, uiFill)
            uiStroke.color = accent; uiStroke.strokeWidth = 1.5f * d; uiStroke.pathEffect = dashEffect
            canvas.drawPath(p, uiStroke); uiStroke.pathEffect = null
        }
        // точки многоугольника / угла / окружности по 3 точкам
        if (taps.isNotEmpty()) {
            uiFill.color = accent
            for (t in taps) canvas.drawCircle(sx(t.x), sy(t.y), 5f * d, uiFill)
        }
        // лазер
        if (laser.isNotEmpty()) {
            val now = SystemClock.uptimeMillis()
            laser.removeAll { now - it.t > 1100 }
            val lc = colorOf(Tool.LASER)
            for (i in 1 until laser.size) {
                val a = laser[i - 1]; val b = laser[i]
                if (b.t - a.t > 120) continue
                val age = (now - b.t) / 1100f
                val alpha = (1f - age).coerceIn(0f, 1f)
                uiStroke.strokeCap = Paint.Cap.ROUND
                uiStroke.color = El.withAlpha(lc, alpha * 0.25f); uiStroke.strokeWidth = 14f * d
                canvas.drawLine(sx(a.x), sy(a.y), sx(b.x), sy(b.y), uiStroke)
                uiStroke.color = El.withAlpha(lc, alpha); uiStroke.strokeWidth = 4f * d
                canvas.drawLine(sx(a.x), sy(a.y), sx(b.x), sy(b.y), uiStroke)
            }
            uiStroke.strokeCap = Paint.Cap.BUTT
            if (laser.isNotEmpty()) postInvalidateOnAnimation()
        }
        // привязка
        snapMark?.let {
            uiStroke.color = Color.rgb(236, 72, 153); uiStroke.strokeWidth = 2f * d
            canvas.drawCircle(sx(it.x), sy(it.y), 8f * d, uiStroke)
        }
    }

    private fun drawScreenOverlays(canvas: Canvas) {
        val d = resources.displayMetrics.density
        if (protractorVisible) drawProtractor(canvas)
        if (rulerVisible) drawRuler(canvas)
        // курсор наведения
        if (hovering && prefs.hoverCursor) {
            val t = activeTool
            val r = when (t) {
                Tool.ERASER -> widthOf(Tool.ERASER) / 2
                Tool.PEN, Tool.PENCIL, Tool.MARKER -> max(widthOf(t) * scale / 2, 2f)
                else -> 3f * d
            }
            uiStroke.color = if (t == Tool.ERASER) Color.argb(160, 100, 100, 100) else El.withAlpha(colorOf(t), 0.7f)
            uiStroke.strokeWidth = 1.2f * d
            canvas.drawCircle(hoverX, hoverY, r, uiStroke)
            if (t != Tool.ERASER && t != Tool.PEN && t != Tool.PENCIL && t != Tool.MARKER) {
                canvas.drawLine(hoverX - 9 * d, hoverY, hoverX - 4 * d, hoverY, uiStroke)
                canvas.drawLine(hoverX + 4 * d, hoverY, hoverX + 9 * d, hoverY, uiStroke)
                canvas.drawLine(hoverX, hoverY - 9 * d, hoverX, hoverY - 4 * d, uiStroke)
                canvas.drawLine(hoverX, hoverY + 4 * d, hoverX, hoverY + 9 * d, uiStroke)
            }
        }
        // подсказка с размерами
        val h = hud
        if (h != null) {
            uiText.color = Color.WHITE
            val tw = uiText.measureText(h)
            val bx = (hudX + 24 * d).coerceAtMost(width - tw - 24 * d)
            val by = (hudY - 30 * d).coerceAtLeast(40 * d)
            uiFill.color = Color.argb(215, 24, 24, 40)
            canvas.drawRoundRect(bx - 10 * d, by - 20 * d, bx + tw + 10 * d, by + 8 * d, 10 * d, 10 * d, uiFill)
            canvas.drawText(h, bx, by, uiText)
        }
    }

    private fun drawRuler(canvas: Canvas) {
        val d = resources.displayMetrics.density
        canvas.save()
        canvas.translate(rcx, rcy)
        canvas.rotate(Math.toDegrees(rAng.toDouble()).toFloat())
        val L = rLen; val T = rThick
        uiFill.color = Color.argb(150, 235, 238, 250)
        canvas.drawRoundRect(-L / 2, -T / 2, L / 2, T / 2, 10 * d, 10 * d, uiFill)
        uiStroke.color = Color.argb(200, 46, 42, 140); uiStroke.strokeWidth = 1.5f * d
        canvas.drawRoundRect(-L / 2, -T / 2, L / 2, T / 2, 10 * d, 10 * d, uiStroke)
        // деления в сантиметрах мира
        val cm = pxPerCm * scale
        var stepMm = cm / 10f
        val showMm = stepMm >= 4f
        uiStroke.strokeWidth = 1f * d
        uiStroke.color = Color.argb(220, 40, 40, 60)
        uiText.color = Color.argb(230, 40, 40, 60)
        uiText.textAlign = Paint.Align.CENTER
        val n = (L / 2 / (if (showMm) stepMm else cm)).toInt()
        if (!showMm) stepMm = cm
        var labelEvery = 1
        while (cm * labelEvery < 34 * d) labelEvery *= 2
        for (k in -n..n) {
            val x = k * stepMm
            val isCm = if (showMm) k % 10 == 0 else true
            val isHalf = showMm && k % 5 == 0
            val len = if (isCm) 18f * d else if (isHalf) 12f * d else 7f * d
            canvas.drawLine(x, -T / 2, x, -T / 2 + len, uiStroke)
            canvas.drawLine(x, T / 2, x, T / 2 - len, uiStroke)
            if (isCm) {
                val cmIdx = if (showMm) k / 10 else k
                if (cmIdx % labelEvery == 0) canvas.drawText("${abs(cmIdx)}", x, -T / 2 + 32 * d, uiText)
            }
        }
        val deg = ((-Math.toDegrees(rAng.toDouble()) % 180 + 180) % 180).roundToInt()
        uiText.textSize = 15f * d
        canvas.drawText("$deg°", 0f, T / 2 - 22 * d, uiText)
        uiText.textSize = 13f * d
        uiText.textAlign = Paint.Align.LEFT
        canvas.restore()
    }

    private fun drawProtractor(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val R = pR
        canvas.save()
        canvas.translate(pcx, pcy)
        canvas.rotate(Math.toDegrees(pAng.toDouble()).toFloat())
        val oval = RectF(-R, -R, R, R)
        uiFill.color = Color.argb(140, 235, 238, 250)
        canvas.drawArc(oval, 180f, 180f, true, uiFill)
        uiStroke.color = Color.argb(200, 46, 42, 140); uiStroke.strokeWidth = 1.5f * d
        canvas.drawArc(oval, 180f, 180f, true, uiStroke)
        val inner = R - 46 * d
        uiStroke.color = Color.argb(90, 46, 42, 140)
        canvas.drawArc(RectF(-inner, -inner, inner, inner), 180f, 180f, false, uiStroke)
        uiStroke.color = Color.argb(220, 40, 40, 60); uiStroke.strokeWidth = 1f * d
        uiText.color = Color.argb(230, 40, 40, 60)
        uiText.textAlign = Paint.Align.CENTER
        uiText.textSize = 10.5f * d
        for (deg in 0..180) {
            val len = when { deg % 10 == 0 -> 16f * d; deg % 5 == 0 -> 11f * d; else -> 6f * d }
            val a = Math.toRadians(180.0 + deg)
            val c = cos(a).toFloat(); val sn = sin(a).toFloat()
            canvas.drawLine(c * R, sn * R, c * (R - len), sn * (R - len), uiStroke)
            if (deg % 10 == 0) {
                val rr = R - 26 * d
                canvas.drawText("$deg", c * rr, sn * rr + 4 * d, uiText)
                val r2 = R - 39 * d
                if (deg in 10..170) { uiText.color = Color.argb(150, 46, 42, 140); canvas.drawText("${180 - deg}", c * r2, sn * r2 + 4 * d, uiText); uiText.color = Color.argb(230, 40, 40, 60) }
            }
        }
        uiFill.color = accent
        canvas.drawCircle(0f, 0f, 3.5f * d, uiFill)
        canvas.drawLine(0f, 0f, 0f, -14f * d, uiStroke)
        uiText.textSize = 13f * d
        uiText.textAlign = Paint.Align.LEFT
        canvas.restore()
    }

    private fun protractorLocal(sx: Float, sy: Float): PointF {
        val dx = sx - pcx; val dy = sy - pcy
        val c = cos(-pAng); val s = sin(-pAng)
        return PointF(dx * c - dy * s, dx * s + dy * c)
    }

    private fun protractorHit(sx: Float, sy: Float): Boolean {
        val p = protractorLocal(sx, sy)
        return p.y <= 10f && hypot(p.x, p.y) <= pR
    }

    /** 2 — дуга транспортира, 3 — его основание. */
    private fun protractorLock(sx: Float, sy: Float): Int {
        val p = protractorLocal(sx, sy)
        val d = resources.displayMetrics.density
        if (p.y <= 12f && abs(hypot(p.x, p.y) - pR) < 26f * d) return 2
        if (abs(p.y) < 18f * d && abs(p.x) <= pR) return 3
        return 0
    }

    private fun protractorProject(sx: Float, sy: Float, lock: Int): PointF {
        val p = protractorLocal(sx, sy)
        val q = if (lock == 2) {
            val l = hypot(p.x, p.y).coerceAtLeast(1f)
            PointF(p.x / l * pR, p.y / l * pR)
        } else PointF(p.x.coerceIn(-pR, pR), 0f)
        val c = cos(pAng); val s = sin(pAng)
        return PointF(pcx + q.x * c - q.y * s, pcy + q.x * s + q.y * c)
    }

    private fun lockProject(sx: Float, sy: Float): PointF =
        if (rulerLock == 2 || rulerLock == 3) protractorProject(sx, sy, rulerLock) else rulerProject(sx, sy, rulerLock)

    private fun protractorAngleDeg(sx: Float, sy: Float): Double {
        val p = protractorLocal(sx, sy)
        return Math.toDegrees(atan2(-p.y.toDouble(), -p.x.toDouble()))
    }

    // ------------------------------------------------------------------ ввод: роли указателей

    private val ROLE_PEN = 1
    private val ROLE_NAV = 2
    private val ROLE_IGNORE = 3
    private val ROLE_RULER = 4
    private val ROLE_PROTRACTOR = 5
    private val roles = HashMap<Int, Int>()
    private var penId = -1
    private var penIsStylus = false
    private var lastStylusTime = 0L
    private val navPts = HashMap<Int, PointF>()
    private var navPrevDist = 0f
    private var navPrevCx = 0f
    private var navPrevCy = 0f
    private var tapStart = 0L
    private var tapSecondDown = 0L
    private var tapMaxFingers = 0
    private var tapMoved = false
    /** В текущем жесте была ладонь — все остальные касания пальцами игнорируются до отрыва всех пальцев. */
    private var palmGesture = false
    private val rulerPts = HashMap<Int, PointF>()
    var lastTouchMajor = 0f; private set

    /** Эффективный режим ввода с учётом автоопределения. */
    var passivePenConnected = false

    fun effectiveInputMode(): Int = when (prefs.inputMode) {
        0 -> if (prefs.stylusSeen) 1 else if (passivePenConnected) 2 else 3
        else -> prefs.inputMode
    }

    private fun stylusDetected() {
        lastStylusTime = SystemClock.uptimeMillis()
        if (!prefs.stylusSeen) {
            prefs.stylusSeen = true
            host?.onStylusDetected()
        }
    }

    private fun isStylusType(tt: Int) = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER

    private fun classify(e: MotionEvent, idx: Int): Int {
        val tt = e.getToolType(idx)
        if (isStylusType(tt)) { stylusDetected(); return ROLE_PEN }
        if (tt == MotionEvent.TOOL_TYPE_MOUSE) return ROLE_PEN
        lastTouchMajor = e.getTouchMajor(idx)
        val mode = effectiveInputMode()
        // ладонь: касание во время работы стилуса или сразу после наведения/отрыва пера
        val now = SystemClock.uptimeMillis()
        if (palmGesture) return ROLE_IGNORE
        if ((penId != -1 && penIsStylus) || now - lastStylusTime < 500) { palmGesture = mode != 3; return ROLE_IGNORE }
        if (mode != 3 && prefs.palmReject && isPalm(e, idx)) { palmGesture = true; return ROLE_IGNORE }
        if (rulerVisible && rulerHit(e.getX(idx), e.getY(idx)) && penId == -1) return ROLE_RULER
        if (protractorVisible && protractorHit(e.getX(idx), e.getY(idx)) && penId == -1) return ROLE_PROTRACTOR
        return when (mode) {
            1 -> if (prefs.canvasLock) ROLE_IGNORE else ROLE_NAV
            2 -> {
                val sz = lastTouchMajor
                when {
                    sz > prefs.palmSize * 3f -> ROLE_IGNORE
                    sz <= prefs.palmSize -> if (navPts.isEmpty()) ROLE_PEN else ROLE_NAV
                    else -> ROLE_NAV
                }
            }
            else -> if (navPts.isEmpty() && penId == -1) ROLE_PEN else if (prefs.canvasLock) ROLE_IGNORE else ROLE_NAV
        }
    }

    /** Крупное пятно касания — ладонь или ребро ладони. */
    private fun isPalm(e: MotionEvent, idx: Int): Boolean {
        val d = resources.displayMetrics.density
        val major = e.getTouchMajor(idx)
        val limit = max(prefs.palmSize * 4f, 90f * d)
        return major > limit
    }

    private fun handleButtons(e: MotionEvent) {
        val tt = e.getToolType(0)
        var mask = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY
        if (isStylusType(tt)) mask = mask or MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY
        val st = e.buttonState and mask
        if ((st != 0) != (lastButtons != 0)) {
            if (st != 0) buttons.press() else buttons.release()
        }
        lastButtons = st
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        handleButtons(e)
        val tt = e.getToolType(0)
        if (isStylusType(tt)) stylusDetected()
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                hovering = true; hoverX = e.x; hoverY = e.y
                eraserTip = tt == MotionEvent.TOOL_TYPE_ERASER
                invalidate()
            }
            MotionEvent.ACTION_HOVER_EXIT -> { hovering = false; invalidate() }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        handleButtons(e)
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (e.metaState and android.view.KeyEvent.META_CTRL_ON != 0) zoomAround(if (v > 0) 1.1f else 0.9f, e.x, e.y)
            else { ty += v * 60f; tx -= e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 60f; saveView(); invalidateCache() }
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        handleButtons(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> pointerDown(e, e.actionIndex)
            MotionEvent.ACTION_MOVE -> pointerMove(e)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> pointerUp(e, e.actionIndex)
            MotionEvent.ACTION_CANCEL -> {
                if (penId != -1) cancelOp()
                penId = -1; roles.clear(); navPts.clear(); rulerPts.clear(); endNav()
            }
        }
        return true
    }

    private fun pointerDown(e: MotionEvent, idx: Int) {
        val id = e.getPointerId(idx)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            tapStart = SystemClock.uptimeMillis(); tapSecondDown = 0L; tapMaxFingers = 0; tapMoved = false; palmGesture = false
        }
        var role = classify(e, idx)
        val tt = e.getToolType(idx)
        if (role == ROLE_PEN) {
            if (penId != -1) {
                // второй палец при рисовании пальцем → переходим к навигации
                if (!penIsStylus && !isStylusType(tt)) {
                    val pIdx = e.findPointerIndex(penId)
                    cancelOp()
                    roles[penId] = ROLE_NAV
                    if (pIdx >= 0) navPts[penId] = PointF(e.getX(pIdx), e.getY(pIdx))
                    penId = -1
                    role = ROLE_NAV
                } else { roles[id] = ROLE_IGNORE; return }
            } else if (isStylusType(tt) && navPts.isNotEmpty()) {
                // стилус важнее жестов пальцами
                for (k in navPts.keys) roles[k] = ROLE_IGNORE
                navPts.clear(); endNav()
            }
        }
        roles[id] = role
        if (role == ROLE_IGNORE && palmGesture && navPts.isNotEmpty()) {
            for (k in navPts.keys) roles[k] = ROLE_IGNORE
            navPts.clear(); endNav()
        }
        when (role) {
            ROLE_PEN -> {
                penId = id
                penIsStylus = isStylusType(tt)
                eraserTip = tt == MotionEvent.TOOL_TYPE_ERASER
                if (penIsStylus) { requestUnbufferedDispatch(e); hovering = false }
                val x = e.getX(idx); val y = e.getY(idx)
                toolDown(wx(x), wy(y), pressureOf(e, idx, -1), x, y)
            }
            ROLE_NAV -> {
                navPts[id] = PointF(e.getX(idx), e.getY(idx))
                if (navPts.size == 2 && tapSecondDown == 0L) tapSecondDown = SystemClock.uptimeMillis()
                tapMaxFingers = max(tapMaxFingers, navPts.size)
                resetNav()
            }
            ROLE_RULER, ROLE_PROTRACTOR -> {
                rulerPts[id] = PointF(e.getX(idx), e.getY(idx))
                rulerTarget = role
            }
        }
    }

    private fun pressureOf(e: MotionEvent, idx: Int, h: Int): Float {
        val tt = e.getToolType(idx)
        if (!prefs.pressure || !isStylusType(tt)) return 0.55f
        val p = if (h < 0) e.getPressure(idx) else e.getHistoricalPressure(idx, h)
        return p.coerceIn(0.02f, 1f)
    }

    private fun pointerMove(e: MotionEvent) {
        // перо
        if (penId != -1) {
            val idx = e.findPointerIndex(penId)
            if (idx >= 0) {
                val act = activeTool
                val hist = if (act == Tool.PEN || act == Tool.PENCIL || act == Tool.MARKER || act == Tool.ERASER || act == Tool.LASER) e.historySize else 0
                for (h in 0 until hist) {
                    val x = e.getHistoricalX(idx, h); val y = e.getHistoricalY(idx, h)
                    toolMove(wx(x), wy(y), pressureOf(e, idx, h), x, y)
                }
                val x = e.getX(idx); val y = e.getY(idx)
                toolMove(wx(x), wy(y), pressureOf(e, idx, -1), x, y)
            }
        }
        // навигация
        if (navPts.isNotEmpty()) {
            for (k in navPts.keys) {
                val i = e.findPointerIndex(k)
                if (i >= 0) {
                    val p = navPts[k]!!
                    if (hypot(e.getX(i) - p.x, e.getY(i) - p.y) > 12f && SystemClock.uptimeMillis() - tapStart > 0) tapMoved = tapMoved || hypot(e.getX(i) - p.x, e.getY(i) - p.y) > 18f
                    p.set(e.getX(i), e.getY(i))
                }
            }
            navUpdate()
        }
        // линейка
        if (rulerPts.isNotEmpty()) {
            val ids = rulerPts.keys.toList()
            val old = ids.map { PointF(rulerPts[it]!!.x, rulerPts[it]!!.y) }
            for (k in ids) { val i = e.findPointerIndex(k); if (i >= 0) rulerPts[k]!!.set(e.getX(i), e.getY(i)) }
            val nw = ids.map { rulerPts[it]!! }
            if (rulerTarget == ROLE_PROTRACTOR) {
                if (ids.size == 1) { pcx += nw[0].x - old[0].x; pcy += nw[0].y - old[0].y }
                else {
                    val oa = atan2(old[1].y - old[0].y, old[1].x - old[0].x)
                    val na = atan2(nw[1].y - nw[0].y, nw[1].x - nw[0].x)
                    pcx += (nw[0].x + nw[1].x - old[0].x - old[1].x) / 2; pcy += (nw[0].y + nw[1].y - old[0].y - old[1].y) / 2
                    pAng += na - oa
                    val deg = Math.toDegrees(pAng.toDouble()); val sn = Math.round(deg / 45.0) * 45.0
                    if (abs(deg - sn) < 1.2) pAng = Math.toRadians(sn).toFloat()
                }
            } else if (ids.size == 1) {
                rcx += nw[0].x - old[0].x; rcy += nw[0].y - old[0].y
            } else if (ids.size >= 2) {
                val oc = PointF((old[0].x + old[1].x) / 2, (old[0].y + old[1].y) / 2)
                val nc = PointF((nw[0].x + nw[1].x) / 2, (nw[0].y + nw[1].y) / 2)
                val oa = atan2(old[1].y - old[0].y, old[1].x - old[0].x)
                val na = atan2(nw[1].y - nw[0].y, nw[1].x - nw[0].x)
                rcx += nc.x - oc.x; rcy += nc.y - oc.y
                rAng += na - oa
                // мягкая привязка к 0/45/90°
                val deg = Math.toDegrees(rAng.toDouble())
                val sn = Math.round(deg / 45.0) * 45.0
                if (abs(deg - sn) < 1.2) rAng = Math.toRadians(sn).toFloat()
            }
            invalidate()
        }
    }

    private fun pointerUp(e: MotionEvent, idx: Int) {
        val id = e.getPointerId(idx)
        val role = roles.remove(id)
        when (role) {
            ROLE_PEN -> if (id == penId) {
                val x = e.getX(idx); val y = e.getY(idx)
                toolUp(wx(x), wy(y))
                penId = -1
                if (penIsStylus) lastStylusTime = SystemClock.uptimeMillis()
                eraserTip = false
            }
            ROLE_NAV -> {
                navPts.remove(id)
                if (navPts.isEmpty()) {
                    val now = SystemClock.uptimeMillis()
                    val dt = now - tapStart
                    // строгий жест: пальцы касаются почти одновременно, быстро и без сдвига, и не сразу после пера
                    if (prefs.gestureUndo && !tapMoved && !palmGesture && dt < 260 && tapSecondDown != 0L &&
                        tapSecondDown - tapStart < 120 && now - lastStylusTime > 1200) {
                        if (tapMaxFingers == 2) { undo(); host?.toast("Отменено (касание двумя пальцами)") }
                        else if (tapMaxFingers == 3) redo()
                    }
                    endNav()
                } else resetNav()
            }
            ROLE_RULER, ROLE_PROTRACTOR -> rulerPts.remove(id)
        }
        if (e.actionMasked == MotionEvent.ACTION_UP) { roles.clear(); navPts.clear(); rulerPts.clear(); if (navigating) endNav() }
    }

    private fun resetNav() {
        if (navPts.isEmpty()) return
        var cx = 0f; var cy = 0f
        for (p in navPts.values) { cx += p.x; cy += p.y }
        cx /= navPts.size; cy /= navPts.size
        navPrevCx = cx; navPrevCy = cy
        navPrevDist = if (navPts.size >= 2) navPts.values.take(2).let { hypot(it[0].x - it[1].x, it[0].y - it[1].y) } else 0f
    }

    private fun navUpdate() {
        if (prefs.canvasLock) return
        if (navPts.size == 1 && !prefs.fingerPan && effectiveInputMode() != 3) return
        var cx = 0f; var cy = 0f
        for (p in navPts.values) { cx += p.x; cy += p.y }
        cx /= navPts.size; cy /= navPts.size
        navigating = true
        if (navPts.size >= 2) {
            val pts = navPts.values.take(2)
            val dist = hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y)
            if (navPrevDist > 10f && dist > 10f) {
                val f = dist / navPrevDist
                val ns = (scale * f).coerceIn(MIN_SCALE, MAX_SCALE)
                val wxp = wx(navPrevCx); val wyp = wy(navPrevCy)
                scale = ns
                tx = cx - wxp * ns; ty = cy - wyp * ns
            }
            navPrevDist = dist
        } else {
            tx += cx - navPrevCx; ty += cy - navPrevCy
        }
        navPrevCx = cx; navPrevCy = cy
        saveView()
        invalidate()
    }

    private fun endNav() {
        if (navigating) {
            navigating = false
            invalidateCache()
            host?.onStateChanged()
        }
    }

    private fun rulerLocal(sx: Float, sy: Float): PointF {
        val dx = sx - rcx; val dy = sy - rcy
        val c = cos(-rAng); val s = sin(-rAng)
        return PointF(dx * c - dy * s, dx * s + dy * c)
    }

    private fun rulerHit(sx: Float, sy: Float): Boolean {
        val p = rulerLocal(sx, sy)
        return abs(p.x) <= rLen / 2 && abs(p.y) <= rThick / 2
    }

    /** Проекция экранной точки на край линейки. */
    private fun rulerProject(sx: Float, sy: Float, edge: Int): PointF {
        val p = rulerLocal(sx, sy)
        val v = edge * rThick / 2
        val c = cos(rAng); val s = sin(rAng)
        return PointF(rcx + p.x * c - v * s, rcy + p.x * s + v * c)
    }

    // ------------------------------------------------------------------ привязки

    private fun snap(x: Float, y: Float, objects: Boolean = true): PointF {
        snapMark = null
        val tol = 16f / scale
        if (objects && prefs.snapObjects) {
            var best: PointF? = null
            var bd = tol
            val ctx = dctx
            for (e in doc.els) {
                if (e is StrokeEl) continue
                for (p in e.snapPoints(ctx)) {
                    val dd = Geo.dist(x, y, p.x, p.y)
                    if (dd < bd) { bd = dd; best = p }
                }
            }
            if (best != null) { snapMark = best; return PointF(best.x, best.y) }
        }
        if (prefs.snapGrid) {
            val ax = doc.axesAt(x, y)
            if (ax != null) {
                val s = ax.snap(x, y)
                if (Geo.dist(s.x, s.y, x, y) < tol * 0.8f) return s
                return PointF(x, y)
            }
            val s = Paper.snap(doc.paper, x, y)
            if (s != null && Geo.dist(s.first, s.second, x, y) < tol * 0.7f) return PointF(s.first, s.second)
        }
        return PointF(x, y)
    }

    /** Привязка, не цепляющаяся за точки самого перетаскиваемого объекта. */
    private fun snapExcept(x: Float, y: Float, self: El): PointF {
        snapMark = null
        val tol = 16f / scale
        if (prefs.snapObjects) {
            var best: PointF? = null; var bd = tol
            val ctx = dctx
            for (e in doc.els) {
                if (e === self || e is StrokeEl) continue
                for (p in e.snapPoints(ctx)) { val dd = Geo.dist(x, y, p.x, p.y); if (dd < bd) { bd = dd; best = p } }
            }
            if (best != null) { snapMark = best; return PointF(best.x, best.y) }
        }
        return snap(x, y, false)
    }

    private fun snapAngle(ax: Float, ay: Float, bx: Float, by: Float): PointF {
        val len = Geo.dist(ax, ay, bx, by)
        if (len < 1f) return PointF(bx, by)
        val a = Math.toDegrees(atan2((by - ay).toDouble(), (bx - ax).toDouble()))
        val sn = Math.round(a / 15.0) * 15.0
        if (abs(a - sn) < 3.5) {
            val r = Math.toRadians(sn)
            return PointF(ax + (len * cos(r)).toFloat(), ay + (len * sin(r)).toFloat())
        }
        return PointF(bx, by)
    }

    private fun unitAt(x1: Float, y1: Float, x2: Float, y2: Float): Pair<Float, String> {
        val a = doc.axesAt(x1, y1)
        if (a != null && a === doc.axesAt(x2, y2)) return a.unit to ""
        return pxPerCm to "см"
    }

    private fun lenText(px: Float, x1: Float, y1: Float, x2: Float, y2: Float): String {
        val (u, n) = unitAt(x1, y1, x2, y2)
        return Expr.fmt((px / u).toDouble(), 2) + if (n.isNotEmpty()) " $n" else " ед."
    }

    // ------------------------------------------------------------------ автоматические имена

    fun nextPointName(): String {
        val used = HashSet<String>()
        for (e in doc.els) {
            if (e is PointEl) used.add(e.name)
            if (e is PolyEl) e.names.split(',').forEach { used.add(it.trim()) }
            if (e is TextEl) used.add(e.text.trim())
        }
        for (k in 0..9) for (c in 'A'..'Z') {
            val n = if (k == 0) "$c" else "${c}_$k"
            if (n !in used) return n
        }
        return "P"
    }

    private fun nextNames(count: Int): String {
        val used = HashSet<String>()
        for (e in doc.els) {
            if (e is PointEl) used.add(e.name)
            if (e is PolyEl) e.names.split(',').forEach { used.add(it.trim()) }
        }
        val out = ArrayList<String>()
        var k = 0
        outer@ while (out.size < count) {
            for (c in 'A'..'Z') {
                val n = if (k == 0) "$c" else "${c}_$k"
                if (n !in used && n !in out) { out.add(n); if (out.size == count) break@outer }
            }
            k++
            if (k > 20) break
        }
        return out.joinToString(",")
    }

    private fun nextVectorName(): String {
        val used = doc.els.filterIsInstance<LineEl>().map { it.label }.joinToString(" ")
        for (c in "abcdefghklmnpqrsuvw") if (!used.contains("\\vec{$c}")) return "\\vec{$c}"
        return "\\vec{v}"
    }

    private fun nextForceName(): String {
        val used = doc.els.filterIsInstance<LineEl>().map { it.label }.toSet()
        for (k in 1..60) if ("\\vec{F}_$k" !in used) return "\\vec{F}_$k"
        return "\\vec{F}"
    }

    private fun nextAngleName(): String {
        val used = doc.els.filterIsInstance<AngleEl>().map { it.label }.toSet()
        for (c in listOf("α", "β", "γ", "δ", "φ", "ψ", "θ", "ω")) if (c !in used) return c
        return "α"
    }

    // ------------------------------------------------------------------ операции инструментов

    private fun cancelOp() {
        handler.removeCallbacks(recogRun)
        preview = null; curStroke = null; hud = null; snapMark = null; recognized = null
        lasso.clear(); selOp = 0; linkFrom = null
        if (activeTool != Tool.SHAPE && activeTool != Tool.ANGLE && activeTool != Tool.CIRCLE) taps.clear()
        if (activeTool != Tool.STRING) stringChain.clear()
        opTx?.commit(); opTx = null
        if (liveIds.isNotEmpty()) { liveIds.clear(); invalidateCache() }
        invalidate()
    }

    private val recogRun = Runnable { tryRecognize() }

    private fun toolDown(x: Float, y: Float, p: Float, sxp: Float, syp: Float) {
        lastW.set(x, y)
        dragStart.set(x, y); dragCur.set(x, y)
        hudX = sxp; hudY = syp
        when (val t = activeTool) {
            Tool.PEN, Tool.PENCIL, Tool.MARKER -> {
                val s = StrokeEl()
                s.kind = when (t) { Tool.PENCIL -> 1; Tool.MARKER -> 2; else -> if (prefs.pressure) 0 else 1 }
                s.color = colorOf(t); s.width = widthOf(t)
                rulerLock = 0
                var px = x; var py = y
                if (rulerVisible) {
                    val lp = rulerLocal(sxp, syp)
                    if (abs(lp.x) <= rLen / 2) {
                        if (abs(lp.y + rThick / 2) < 40f) rulerLock = -1
                        else if (abs(lp.y - rThick / 2) < 40f) rulerLock = 1
                    }
                }
                if (rulerLock == 0 && protractorVisible) rulerLock = protractorLock(sxp, syp)
                if (rulerLock != 0) { val q = lockProject(sxp, syp); px = wx(q.x); py = wy(q.y) }
                if (rulerLock == 2) arcStartAng = protractorAngleDeg(sxp, syp)
                s.add(px, py, p)
                smooth.set(px, py)
                curStroke = s; preview = s; recognized = null
                liveReset()
                stillPos.set(x, y)
                if (prefs.shapeRecog && rulerLock == 0) { handler.removeCallbacks(recogRun); handler.postDelayed(recogRun, 650) }
            }
            Tool.ERASER -> {
                opTx = doc.begin()
                eraseAt(x, y, x, y)
            }
            Tool.SELECT -> selectDown(x, y, sxp, syp)
            Tool.LINE -> {
                val s = snap(x, y); dragStart.set(s.x, s.y)
                val l = makeLine(s.x, s.y, s.x, s.y)
                preview = l
            }
            Tool.CIRCLE -> {
                if (circleMode == 3) return
                val s = snap(x, y); dragStart.set(s.x, s.y)
                arcTrace.clear()
                preview = CircleEl().also { it.cx = s.x; it.cy = s.y; it.rx = 0.1f; it.ry = 0.1f; it.color = colorOf(t); it.width = widthOf(t); it.showCenter = circleMode == 0 }
            }
            Tool.SHAPE -> {
                if (shapeMode == SHAPE_POLY) return
                val s = snap(x, y); dragStart.set(s.x, s.y)
            }
            Tool.AXES, Tool.STAMP -> {
                val s = snap(x, y, false); dragStart.set(s.x, s.y); dragCur.set(s.x, s.y)
            }
            Tool.LINK -> {
                linkFrom = hitTop(x, y, 14f / scale) { it !is LinkEl }
                if (linkFrom == null) host?.toast("Начните связь на объекте")
            }
            Tool.LASER -> { laser.add(LaserPt(x, y, SystemClock.uptimeMillis())); invalidate() }
            Tool.HAND -> {}
            else -> {}
        }
        invalidate()
    }

    private fun toolMove(x: Float, y: Float, p: Float, sxp: Float, syp: Float) {
        val px = lastW.x; val py = lastW.y
        lastW.set(x, y)
        hudX = sxp; hudY = syp
        when (val t = activeTool) {
            Tool.PEN, Tool.PENCIL, Tool.MARKER -> {
                val rec = recognized
                if (rec != null) { adjustRecognized(rec, x, y); invalidate(); return }
                val s = curStroke ?: return
                var nx = x; var ny = y
                if (rulerLock != 0) {
                    val q = lockProject(sxp, syp); nx = wx(q.x); ny = wy(q.y)
                    if (rulerLock == 2) hud = "∠ ${Expr.fmt(abs(protractorAngleDeg(sxp, syp) - arcStartAng), 1)}°"
                    else if (rulerLock == 3 || rulerLock == -1 || rulerLock == 1) {
                        val s0 = s.x(0) to s.y(0)
                        hud = lenText(Geo.dist(s0.first, s0.second, nx, ny), s0.first, s0.second, nx, ny)
                    }
                }
                else {
                    val k = when (prefs.smoothing) { 0 -> 1f; 1 -> 0.75f; 2 -> 0.55f; 3 -> 0.38f; else -> 0.25f }
                    nx = smooth.x + (x - smooth.x) * k
                    ny = smooth.y + (y - smooth.y) * k
                }
                val lx = s.x(s.n - 1); val ly = s.y(s.n - 1)
                if (Geo.dist(lx, ly, nx, ny) * scale < 0.9f) return
                smooth.set(nx, ny)
                s.add(nx, ny, p)
                if (prefs.shapeRecog && rulerLock == 0 && Geo.dist(stillPos.x, stillPos.y, x, y) * scale > 7f) {
                    stillPos.set(x, y)
                    handler.removeCallbacks(recogRun); handler.postDelayed(recogRun, 650)
                }
                if (t == Tool.MARKER) invalidate() else invalidate()
            }
            Tool.ERASER -> eraseAt(px, py, x, y)
            Tool.SELECT -> selectMove(x, y)
            Tool.LINE -> {
                var e = snap(x, y)
                if (snapMark == null) e = snapAngle(dragStart.x, dragStart.y, e.x, e.y)
                val l = preview as? LineEl ?: return
                l.x2 = e.x; l.y2 = e.y
                val len = Geo.dist(l.x1, l.y1, l.x2, l.y2)
                val ang = -Geo.angleDeg(l.x1, l.y1, l.x2, l.y2)
                hud = "${lenText(len, l.x1, l.y1, l.x2, l.y2)}   ∠ ${Expr.fmt(((ang + 360) % 360).toDouble(), 1)}°"
            }
            Tool.CIRCLE -> {
                val c = preview as? CircleEl ?: return
                val e = snap(x, y)
                when (circleMode) {
                    0 -> { val r = Geo.dist(c.cx, c.cy, e.x, e.y); c.rx = r; c.ry = r; hud = "r = ${lenText(r, c.cx, c.cy, e.x, e.y)}" }
                    1 -> {
                        c.cx = (dragStart.x + e.x) / 2; c.cy = (dragStart.y + e.y) / 2
                        val r = Geo.dist(dragStart.x, dragStart.y, e.x, e.y) / 2; c.rx = r; c.ry = r
                        hud = "d = ${lenText(r * 2, dragStart.x, dragStart.y, e.x, e.y)}"
                    }
                    2 -> {
                        c.cx = (dragStart.x + e.x) / 2; c.cy = (dragStart.y + e.y) / 2
                        c.rx = abs(e.x - dragStart.x) / 2; c.ry = abs(e.y - dragStart.y) / 2; c.showCenter = false
                        hud = "a = ${lenText(c.rx, c.cx, c.cy, e.x, e.y)}, b = ${lenText(c.ry, c.cx, c.cy, e.x, e.y)}"
                    }
                    4 -> {
                        // выгиб дуги повторяет путь пера; если вести прямо — небольшой выгиб вверх
                        arcTrace.add(PointF(x, y))
                        val a = dragStart
                        val l = Geo.dist(a.x, a.y, e.x, e.y)
                        if (l < 1f) return
                        val nx = (e.y - a.y) / l; val ny = -(e.x - a.x) / l
                        val dev = arcTrace.map { (it.x - a.x) * nx + (it.y - a.y) * ny }.maxByOrNull { abs(it) } ?: 0f
                        val bulge = if (abs(dev) < l * 0.06f) l * 0.25f * (if (ny <= 0f) 1f else -1f) else dev.coerceIn(-l * 1.5f, l * 1.5f)
                        c.setArc(a.x, a.y, (a.x + e.x) / 2 + nx * bulge, (a.y + e.y) / 2 + ny * bulge, e.x, e.y)
                        hud = "r = ${lenText(c.rx, a.x, a.y, e.x, e.y)}   ∠ ${Expr.fmt(Math.toDegrees(abs(c.sweep).toDouble()), 1)}°"
                    }
                }
            }
            Tool.SHAPE -> {
                if (shapeMode == SHAPE_POLY) return
                val e = snap(x, y)
                preview = makeShape(dragStart.x, dragStart.y, e.x, e.y, false)
                hud = "${lenText(abs(e.x - dragStart.x), dragStart.x, dragStart.y, e.x, e.y)} × ${lenText(abs(e.y - dragStart.y), dragStart.x, dragStart.y, e.x, e.y)}"
            }
            Tool.AXES -> {
                val e = snap(x, y, false); dragCur.set(e.x, e.y)
                preview = makeAxes(dragStart.x, dragStart.y, e.x, e.y)
            }
            Tool.STAMP -> {
                dragCur.set(x, y)
                preview = makeStamp(dragStart.x, dragStart.y, x, y)
            }
            Tool.LINK -> {
                val f = linkFrom ?: return
                val b = f.bounds(dctx)
                preview = LineEl().also { it.x1 = b.centerX(); it.y1 = b.centerY(); it.x2 = x; it.y2 = y; it.dash = true; it.arrowEnd = true; it.color = colorOf(Tool.LINK); it.width = widthOf(Tool.LINK) }
            }
            Tool.LASER -> { laser.add(LaserPt(x, y, SystemClock.uptimeMillis())); invalidate() }
            Tool.HAND -> {
                tx += (x - px) * scale; ty += (y - py) * scale
                lastW.set(px, py) // мир под пером не меняется
                saveView(); navigating = true
            }
            else -> {}
        }
        invalidate()
    }

    private fun toolUp(x: Float, y: Float) {
        handler.removeCallbacks(recogRun)
        hud = null
        when (val t = activeTool) {
            Tool.PEN, Tool.PENCIL, Tool.MARKER -> {
                val rec = recognized
                val st = curStroke
                curStroke = null; preview = null; recognized = null
                if (rec != null) { doc.add(rec); commitAppend(rec) }
                else if (st != null && st.n > 0) {
                    if (t != Tool.MARKER && prefs.scribbleErase && rulerLock == 0 && scribbleErase(st)) { invalidate(); return }
                    doc.add(st); commitAppend(st)
                } else invalidate()
            }
            Tool.ERASER -> { opTx?.commit(); opTx = null; contentChanged() }
            Tool.SELECT -> selectUp(x, y)
            Tool.LINE -> {
                val l = preview as? LineEl
                preview = null
                if (l != null && Geo.dist(l.x1, l.y1, l.x2, l.y2) * scale > 6f) {
                    val (u, n) = unitAt(l.x1, l.y1, l.x2, l.y2)
                    l.unit = u; l.unitName = n
                    if (lineMode == 6) { l.label = nextForceName(); l.showLen = false }
                    if (lineMode == 2 && prefs.autoName) {
                        l.label = nextVectorName()
                        val ax = doc.axesAt(l.x1, l.y1)
                        if (ax != null && ax === doc.axesAt(l.x2, l.y2)) {
                            val a = ax.toUnits(l.x1, l.y1); val b = ax.toUnits(l.x2, l.y2)
                            l.label += " = (${Expr.fmt((b.x - a.x).toDouble(), 2)}; ${Expr.fmt((b.y - a.y).toDouble(), 2)})"
                        }
                    }
                    doc.add(l); commitAppend(l)
                }
            }
            Tool.CIRCLE -> {
                if (circleMode == 3) { circleTap(x, y); return }
                val c = preview as? CircleEl
                preview = null
                if (c != null && max(c.rx, c.ry) * scale > 4f && (circleMode != 4 || c.isArc)) {
                    val (u, n) = unitAt(c.cx, c.cy, c.cx + c.rx, c.cy)
                    c.unit = u; c.unitName = n; c.showRadius = circleShowRadius && c.isCircle
                    if (shapeFill && !c.isArc) c.fill = El.withAlpha(c.color, 0.15f)
                    doc.add(c); commitAppend(c)
                }
            }
            Tool.SHAPE -> {
                if (shapeMode == SHAPE_POLY) { polygonTap(x, y); return }
                val e = snap(x, y)
                preview = null
                if (Geo.dist(dragStart.x, dragStart.y, e.x, e.y) * scale > 8f) {
                    val sh = makeShape(dragStart.x, dragStart.y, e.x, e.y, true)
                    doc.add(sh); commitAppend(sh)
                }
            }
            Tool.TEXT -> if (textMode == 3) {
                val hit = hitTop(x, y, 12f / scale) { it is PointEl || it is PolyEl || it is LineEl || it is CircleEl || it is AngleEl || it is StampEl || it is TextEl }
                if (hit != null) host?.requestEdit(hit) else host?.requestText(x, y, null)
            } else {
                val hit = hitTop(x, y, 10f / scale) { it is TextEl || it is TableEl }
                when (hit) {
                    is TextEl -> host?.requestText(hit.x, hit.y, hit)
                    is TableEl -> host?.requestEdit(hit)
                    else -> host?.requestText(x, y, null)
                }
            }
            Tool.POINT -> {
                val s = snap(x, y)
                val pe = PointEl().also {
                    it.x = s.x; it.y = s.y; it.color = colorOf(t); it.width = widthOf(t)
                    it.name = if (prefs.autoName) nextPointName() else ""
                    it.showCoords = doc.axesAt(s.x, s.y) != null
                }
                doc.add(pe); contentChanged()
            }
            Tool.ANGLE -> angleTap(x, y)
            Tool.STRING -> stringTap(x, y)
            Tool.AXES -> {
                val a = makeAxes(dragStart.x, dragStart.y, dragCur.x, dragCur.y)
                preview = null
                doc.add(a); contentChanged()
                host?.toast("Оси готовы. Графики — во вкладке «Матан»")
            }
            Tool.STAMP -> {
                val s = makeStamp(dragStart.x, dragStart.y, dragCur.x, dragCur.y)
                preview = null
                if (prefs.autoName && s.kind in Stamps.MASSES) s.inner = nextMassName()
                doc.add(s); contentChanged()
            }
            Tool.LINK -> {
                val f = linkFrom
                preview = null; linkFrom = null
                if (f != null) {
                    val to = hitTop(x, y, 14f / scale) { it !is LinkEl && it !== f }
                    if (to != null) {
                        val l = LinkEl().also { it.from = f.id; it.to = to.id; it.style = linkStyle; it.color = colorOf(t); it.width = widthOf(t) }
                        doc.add(l); contentChanged()
                        host?.requestLinkLabel(l)
                    } else host?.toast("Отпустите перо на втором объекте")
                }
            }
            Tool.HAND -> { navigating = false; invalidateCache() }
            else -> {}
        }
        snapMark = null
        invalidate()
    }

    // ------------------------------------------------------------------ фигуры

    private fun makeLine(x1: Float, y1: Float, x2: Float, y2: Float) = LineEl().also {
        it.x1 = x1; it.y1 = y1; it.x2 = x2; it.y2 = y2
        it.color = if (lineMode == 6) Ui.FORCE else colorOf(Tool.LINE); it.width = widthOf(Tool.LINE)
        it.arrowEnd = lineMode == 1 || lineMode == 2 || lineMode == 5 || lineMode == 6
        it.arrowStart = lineMode == 5
        it.dash = lineMode == 3
        it.infinite = lineMode == 4
        it.showLen = prefs.showLengths && lineMode != 4
    }

    private fun makeShape(x1: Float, y1: Float, x2: Float, y2: Float, final: Boolean): PolyEl {
        val p = PolyEl()
        p.color = colorOf(Tool.SHAPE); p.width = widthOf(Tool.SHAPE)
        if (shapeFill) p.fill = El.withAlpha(p.color, 0.15f)
        p.pts = shapePts(shapeMode, x1, y1, x2, y2)
        if (final && prefs.autoName) p.names = nextNames(p.count)
        return p
    }

    private fun polygonTap(x: Float, y: Float) {
        val s = snap(x, y)
        if (taps.size >= 3 && Geo.dist(s.x, s.y, taps[0].x, taps[0].y) * scale < 24f) {
            finishPolygon(true); return
        }
        val now = SystemClock.uptimeMillis()
        if (taps.size >= 2 && now - lastTapTime < 350 && Geo.dist(s.x, s.y, lastTapPos.x, lastTapPos.y) * scale < 20f) {
            finishPolygon(false); return
        }
        lastTapTime = now; lastTapPos.set(s.x, s.y)
        taps.add(s)
        val p = PolyEl(); p.color = colorOf(Tool.SHAPE); p.width = widthOf(Tool.SHAPE); p.closed = false
        p.pts = FloatArray(taps.size * 2) { if (it % 2 == 0) taps[it / 2].x else taps[it / 2].y }
        preview = p
        hud = "Вершин: ${taps.size}. Коснитесь первой вершины, чтобы замкнуть; двойное касание — ломаная"
        invalidate()
    }

    fun finishPolygon(closed: Boolean) {
        if (taps.size >= 2) {
            val p = PolyEl(); p.color = colorOf(Tool.SHAPE); p.width = widthOf(Tool.SHAPE); p.closed = closed
            if (closed && shapeFill) p.fill = El.withAlpha(p.color, 0.15f)
            p.pts = FloatArray(taps.size * 2) { if (it % 2 == 0) taps[it / 2].x else taps[it / 2].y }
            if (prefs.autoName) p.names = nextNames(p.count)
            doc.add(p); contentChanged()
        }
        taps.clear(); preview = null; hud = null
        invalidate()
    }

    private fun angleTap(x: Float, y: Float) {
        val s = snap(x, y)
        taps.add(s)
        val a = AngleEl(); a.color = colorOf(Tool.ANGLE); a.width = widthOf(Tool.ANGLE)
        when (taps.size) {
            1 -> { hud = "Коснитесь вершины угла"; preview = null }
            2 -> {
                hud = "Коснитесь второй стороны"
                preview = LineEl().also { it.x1 = taps[0].x; it.y1 = taps[0].y; it.x2 = taps[1].x; it.y2 = taps[1].y; it.color = a.color; it.width = a.width }
            }
            else -> {
                a.ax = taps[0].x; a.ay = taps[0].y; a.vx = taps[1].x; a.vy = taps[1].y; a.bx = taps[2].x; a.by = taps[2].y
                if (prefs.autoName) a.label = nextAngleName()
                doc.add(a); contentChanged()
                taps.clear(); preview = null; hud = null
            }
        }
        invalidate()
    }

    private fun circleTap(x: Float, y: Float) {
        val s = snap(x, y)
        taps.add(s)
        if (taps.size < 3) { hud = "Окружность по 3 точкам: ${taps.size}/3"; invalidate(); return }
        val (ax, ay) = taps[0].x to taps[0].y
        val (bx, by) = taps[1].x to taps[1].y
        val (cx, cy) = taps[2].x to taps[2].y
        val d = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by))
        taps.clear(); hud = null
        if (abs(d) < 1e-3f) { host?.toast("Точки лежат на одной прямой"); invalidate(); return }
        val ux = ((ax * ax + ay * ay) * (by - cy) + (bx * bx + by * by) * (cy - ay) + (cx * cx + cy * cy) * (ay - by)) / d
        val uy = ((ax * ax + ay * ay) * (cx - bx) + (bx * bx + by * by) * (ax - cx) + (cx * cx + cy * cy) * (bx - ax)) / d
        val r = Geo.dist(ux, uy, ax, ay)
        val c = CircleEl().also {
            it.cx = ux; it.cy = uy; it.rx = r; it.ry = r; it.color = colorOf(Tool.CIRCLE); it.width = widthOf(Tool.CIRCLE)
            val (u, n) = unitAt(ux, uy, ux + r, uy); it.unit = u; it.unitName = n; it.showRadius = circleShowRadius
        }
        doc.add(c); contentChanged()
        invalidate()
    }

    private fun makeAxes(x1: Float, y1: Float, x2: Float, y2: Float): AxesEl {
        val a = AxesEl()
        a.color = colorOf(Tool.AXES)
        val w = abs(x2 - x1); val h = abs(y2 - y1)
        val u = Paper.GRID
        a.unit = u
        if (w * scale < 40f || h * scale < 40f) {
            a.ox = x1; a.oy = y1
            a.xMin = -6f; a.xMax = 6f; a.yMin = -5f; a.yMax = 5f
        } else {
            val cx = Paper.snap(1, (x1 + x2) / 2, (y1 + y2) / 2) ?: ((x1 + x2) / 2 to (y1 + y2) / 2)
            a.ox = cx.first; a.oy = cx.second
            a.xMin = ((min(x1, x2) - a.ox) / u).roundToInt().toFloat().coerceAtMost(-1f)
            a.xMax = ((max(x1, x2) - a.ox) / u).roundToInt().toFloat().coerceAtLeast(1f)
            a.yMin = -((max(y1, y2) - a.oy) / u).roundToInt().toFloat().coerceAtLeast(1f)
            a.yMax = -((min(y1, y2) - a.oy) / u).roundToInt().toFloat().coerceAtMost(-1f)
        }
        return a
    }

    private fun makeStamp(x1: Float, y1: Float, x2: Float, y2: Float): StampEl {
        val d = Stamps.def(stampKind)
        val s = StampEl()
        s.kind = stampKind; s.color = colorOf(Tool.STAMP); s.width = widthOf(Tool.STAMP)
        if (Geo.dist(x1, y1, x2, y2) * scale < 20f) {
            s.cx = x1; s.cy = y1; s.w = d.w; s.h = d.h
        } else {
            s.cx = (x1 + x2) / 2; s.cy = (y1 + y2) / 2
            s.w = max(abs(x2 - x1), 10f); s.h = max(abs(y2 - y1), 10f)
        }
        return s
    }

    // ------------------------------------------------------------------ нить и готовые физические схемы

    private fun stringTap(x: Float, y: Float) {
        val hit = hitTop(x, y, 16f / scale) { it !is LinkEl && it !is StringEl && it !is ForcesEl && it !is AxesEl && it !is PlotEl && it !is StrokeEl && it !is TextEl }
        if (hit == null) {
            when {
                stringChain.size >= 2 -> finishString()
                stringChain.isEmpty() -> host?.toast("Коснитесь первого тела: бруска, груза, блока или опоры")
                else -> host?.toast("Коснитесь следующего тела (блок, брусок, потолок…)")
            }
            return
        }
        if (stringChain.isNotEmpty() && stringChain.last() == hit.id) { if (stringChain.size >= 2) finishString(); return }
        stringChain.add(hit.id)
        preview = if (stringChain.size >= 2) StringEl().also { it.ids = stringChain.toLongArray(); it.tension = stringTension } else null
        hud = if (stringChain.size == 1) "Нить: коснитесь следующего тела" else "Нить: ${stringChain.size} тела · ещё тело или пустое место — готово"
        hudX = sx(x); hudY = sy(y)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        host?.onStateChanged()
        invalidate()
    }

    fun finishString() {
        if (stringChain.size >= 2) {
            val st = StringEl().also { it.ids = stringChain.toLongArray(); it.tension = stringTension }
            doc.add(st); contentChanged()
        }
        stringChain.clear(); preview = null; hud = null
        host?.onStateChanged()
        invalidate()
    }

    fun nextMassName(): String {
        val used = doc.els.filterIsInstance<StampEl>().map { it.inner }.toSet()
        for (k in 1..99) if ("m_$k" !in used) return "m_$k"
        return "m"
    }

    private fun stamp(kind: String, x: Float, y: Float): StampEl {
        val d = Stamps.def(kind)
        return StampEl().also {
            it.kind = kind; it.cx = x; it.cy = y; it.w = d.w; it.h = d.h
            it.color = colorOf(Tool.STAMP); it.width = widthOf(Tool.STAMP)
            if (kind in Stamps.MASSES) it.inner = nextMassName()
        }
    }

    /** Готовые схемы: 0 — машина Атвуда, 1 — брусок на столе и груз через блок, 2 — два бруска на нити, 3 — груз на нити под потолком. */
    fun insertScheme(kind: Int) {
        val c = centerWorld()
        val els = ArrayList<El>()
        fun add(e: StampEl): StampEl { els.add(e); doc.els.add(e); return e }
        val tension = "T"
        when (kind) {
            0 -> {
                val p = add(stamp("pulley", c.x, c.y - 150f))
                val w = p.wheelWorld()!!
                val m1 = add(stamp("weight", w[0] - w[2], c.y + 40f))
                val m2 = add(stamp("weight", w[0] + w[2], c.y - 10f))
                els.add(StringEl().also { it.ids = longArrayOf(m1.id, p.id, m2.id); it.tension = tension })
            }
            1 -> {
                val p = add(stamp("pulley_t", c.x + 80f, c.y))
                val w = p.wheelWorld()!!
                val top = c.y - p.h / 2 + w[2] * 2.6f
                val b = add(stamp("block", c.x - 60f, top - 36f))
                val m = add(stamp("weight", w[0] + w[2], c.y + 110f))
                els.add(StringEl().also { it.ids = longArrayOf(b.id, p.id, m.id); it.tension = tension })
            }
            2 -> {
                add(stamp("ground", c.x, c.y + 48f).also { it.w = 520f })
                val a = add(stamp("block", c.x - 150f, c.y))
                val b = add(stamp("block", c.x + 60f, c.y))
                els.add(StringEl().also { it.ids = longArrayOf(a.id, b.id); it.tension = tension })
            }
            else -> {
                val ceil = add(stamp("ceiling", c.x, c.y - 140f))
                val m = add(stamp("weight", c.x, c.y + 20f))
                els.add(StringEl().also { it.ids = longArrayOf(ceil.id, m.id); it.tension = tension })
            }
        }
        doc.els.removeAll(els.toSet())
        doc.add(els)
        selection.clear(); selection.addAll(els)
        if (tool != Tool.SELECT) { prevTool = tool; tool = Tool.SELECT }
        contentChanged()
    }

    // ------------------------------------------------------------------ распознавание фигур (удержание пера)

    private fun tryRecognize() {
        val s = curStroke ?: return
        if (penId == -1 || s.n < 6) return
        val shape = Recognizer.recognize(s, scale) ?: return
        if (s.kind == 2) { host?.toast("Маркер не превращается в фигуры"); return }
        recognized = shape
        preview = shape
        curStroke = null
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    private fun adjustRecognized(e: El, x: Float, y: Float) {
        when (e) {
            is LineEl -> { val p = snapAngle(e.x1, e.y1, x, y); e.x2 = p.x; e.y2 = p.y }
            is CircleEl -> if (e.isCircle) { val r = Geo.dist(e.cx, e.cy, x, y); e.rx = r; e.ry = r }
        }
    }

    // ------------------------------------------------------------------ ластик

    private fun eraseAt(x0: Float, y0: Float, x1: Float, y1: Float) {
        val tx = opTx ?: return
        val r = widthOf(Tool.ERASER) / 2 / scale
        val steps = max(1, (Geo.dist(x0, y0, x1, y1) / (r * 0.7f)).toInt())
        var changed = false
        val ctx = dctx
        for (k in 0..steps) {
            val x = x0 + (x1 - x0) * k / steps
            val y = y0 + (y1 - y0) * k / steps
            val it = doc.els.listIterator(doc.els.size)
            val toReplace = ArrayList<Pair<El, List<StrokeEl>>>()
            val toRemove = ArrayList<El>()
            while (it.hasPrevious()) {
                val e = it.previous()
                if (eraserMode == 1 && e is StrokeEl) {
                    val b = e.bounds(ctx)
                    if (x < b.left - r || x > b.right + r || y < b.top - r || y > b.bottom + r) continue
                    val parts = e.eraseAt(x, y, r) ?: continue
                    toReplace.add(e to parts)
                } else if (e.hit(x, y, r, ctx)) {
                    if (e is AxesEl || e is PlotEl) continue // оси и графики стираются через выделение
                    toRemove.add(e)
                }
            }
            for ((e, parts) in toReplace) {
                val i = doc.els.indexOf(e)
                if (i < 0) continue
                tx.touch(e)
                doc.els.removeAt(i)
                doc.els.addAll(i, parts)
                for (p in parts) tx.added(p)
                changed = true
            }
            if (toRemove.isNotEmpty()) {
                val all = LinkedHashSet<El>(toRemove)
                all.addAll(doc.dependents(toRemove.map { it.id }.toSet()))
                for (e in all) { tx.touch(e) }
                doc.els.removeAll(all)
                changed = true
            }
        }
        if (changed) invalidateCache()
    }

    // ------------------------------------------------------------------ выделение

    private fun hitTop(x: Float, y: Float, tol: Float, filter: (El) -> Boolean = { true }): El? {
        val ctx = dctx
        for (i in doc.els.indices.reversed()) {
            val e = doc.els[i]
            if (e.layer == 1 && filter(e) && e.hit(x, y, tol, ctx)) return e
        }
        for (i in doc.els.indices.reversed()) {
            val e = doc.els[i]
            if (e.layer == 0 && filter(e) && e.hit(x, y, tol, ctx)) return e
        }
        return null
    }

    // ------------------------------------------------------------------ редактирование вершин

    /** Ручки вершин у одиночного выделенного объекта. */
    private fun editHandles(e: El): List<PointF> = when (e) {
        is PolyEl -> List(e.count) { PointF(e.pts[it * 2], e.pts[it * 2 + 1]) }
        is LineEl -> listOf(PointF(e.x1, e.y1), PointF(e.x2, e.y2))
        is CircleEl -> if (e.isArc) listOf(e.arcPoint(0f), e.arcPoint(0.5f), e.arcPoint(1f)) else if (e.isCircle) listOf(PointF(e.cx + e.rx, e.cy)) else listOf(PointF(e.cx + e.rx, e.cy), PointF(e.cx, e.cy + e.ry))
        is AngleEl -> listOf(PointF(e.ax, e.ay), PointF(e.vx, e.vy), PointF(e.bx, e.by))
        is PointEl -> emptyList()
        else -> emptyList()
    }

    private fun setHandle(e: El, i: Int, x: Float, y: Float) {
        when (e) {
            is PolyEl -> { e.pts[i * 2] = x; e.pts[i * 2 + 1] = y }
            is LineEl -> if (i == 0) { e.x1 = x; e.y1 = y } else { e.x2 = x; e.y2 = y }
            is CircleEl -> if (e.isArc) {
                val p = Array(3) { k -> e.arcPoint(k / 2f) }
                p[i] = PointF(x, y)
                if (Geo.dist(p[0].x, p[0].y, p[2].x, p[2].y) > 2f) e.setArc(p[0].x, p[0].y, p[1].x, p[1].y, p[2].x, p[2].y)
            } else if (e.isCircle) { val r = max(2f, Geo.dist(e.cx, e.cy, x, y)); e.rx = r; e.ry = r } else if (i == 0) e.rx = max(2f, abs(x - e.cx)) else e.ry = max(2f, abs(y - e.cy))
            is AngleEl -> when (i) { 0 -> { e.ax = x; e.ay = y }; 1 -> { e.vx = x; e.vy = y }; else -> { e.bx = x; e.by = y } }
        }
        e.invalidateCache()
    }

    private var handleIdx = -1

    private fun handleTarget(): El? = if (selection.size == 1 && activeTool == Tool.SELECT) selection[0] else null

    private fun selectDown(x: Float, y: Float, sxp: Float, syp: Float) {
        val sb = selBounds()
        val d = resources.displayMetrics.density
        handleTarget()?.let { e ->
            val hs = editHandles(e)
            val k = hs.indices.minByOrNull { hypot(sx(hs[it].x) - sxp, sy(hs[it].y) - syp) }
            if (k != null && hypot(sx(hs[k].x) - sxp, sy(hs[k].y) - syp) < 22f * d) {
                handleIdx = k; selOp = 5; beginTransform(); return
            }
        }
        if (sb != null) {
            val r = RectF(sx(sb.left), sy(sb.top), sx(sb.right), sy(sb.bottom)); r.inset(-6f, -6f)
            val hr = 22f * d
            // поворот
            if (hypot(sxp - r.centerX(), syp - (r.top - 34f * d)) < hr) {
                selOp = 4; selCenter.set(sb.centerX(), sb.centerY()); beginTransform(); return
            }
            val corners = listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom)
            for ((i, c) in corners.withIndex()) {
                if (hypot(sxp - c.first, syp - c.second) < hr) {
                    val opp = corners[3 - i]
                    selAnchor.set(wx(opp.first), wy(opp.second))
                    selOp = 3; beginTransform(); return
                }
            }
            if (r.contains(sxp, syp)) { selOp = 2; beginTransform(); return }
        }
        selOp = 1
        lasso.clear(); lasso.add(PointF(x, y))
    }

    private fun beginTransform() {
        opTx = doc.begin()
        val movable = selection.filter { it.movable }
        for (e in movable) opTx!!.touch(e)
        liveIds.clear()
        liveIds.addAll(selection.map { it.id })
        liveIds.addAll(doc.dependents(selection.map { it.id }.toSet()).map { it.id })
        invalidateCache()
    }

    private fun selectMove(x: Float, y: Float) {
        if (selOp == 5) {
            val e = selection.firstOrNull() ?: return
            val sp = snapExcept(x, y, e)
            setHandle(e, handleIdx, sp.x, sp.y)
            if (e is LineEl) hud = lenText(Geo.dist(e.x1, e.y1, e.x2, e.y2), e.x1, e.y1, e.x2, e.y2)
            if (e is CircleEl) hud = "r = " + lenText(e.rx, e.cx, e.cy, e.cx + e.rx, e.cy)
            invalidate(); return
        }
        when (selOp) {
            1 -> { lasso.add(PointF(x, y)); invalidate() }
            2, 3, 4 -> {
                val m = Matrix()
                when (selOp) {
                    2 -> m.setTranslate(x - dragCur.x, y - dragCur.y)
                    3 -> {
                        val d0 = Geo.dist(selAnchor.x, selAnchor.y, dragCur.x, dragCur.y)
                        val d1 = Geo.dist(selAnchor.x, selAnchor.y, x, y)
                        if (d0 < 1e-3f) return
                        val k = (d1 / d0).coerceIn(0.2f, 5f)
                        m.setScale(k, k, selAnchor.x, selAnchor.y)
                    }
                    4 -> {
                        val a0 = atan2(dragCur.y - selCenter.y, dragCur.x - selCenter.x)
                        val a1 = atan2(y - selCenter.y, x - selCenter.x)
                        m.setRotate(Math.toDegrees((a1 - a0).toDouble()).toFloat(), selCenter.x, selCenter.y)
                    }
                }
                for (e in selection) if (e.movable) { e.transform(m); e.invalidateCache() }
                dragCur.set(x, y)
                invalidate()
            }
        }
    }

    private fun selectUp(x: Float, y: Float) {
        when (selOp) {
            1 -> {
                val pts = lasso
                val ctx = dctx
                var len = 0f
                for (i in 1 until pts.size) len += Geo.dist(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y)
                selection.clear()
                if (len * scale < 12f) {
                    // касание: выбрать верхний объект
                    val hit = hitTop(x, y, 12f / scale)
                    val now = SystemClock.uptimeMillis()
                    if (hit != null) {
                        selection.add(hit)
                        if (now - lastTapTime < 400 && Geo.dist(x, y, lastTapPos.x, lastTapPos.y) * scale < 30f) host?.requestEdit(hit)
                    }
                    lastTapTime = now; lastTapPos.set(x, y)
                } else if (selectMode == 1) {
                    val a = pts.first(); val b = pts.last()
                    val r = RectF(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
                    for (e in doc.els) { val bb = e.bounds(ctx); if (r.contains(bb.centerX(), bb.centerY()) && (r.contains(bb) || e !is AxesEl)) selection.add(e) }
                } else {
                    val poly = FloatArray(pts.size * 2) { if (it % 2 == 0) pts[it / 2].x else pts[it / 2].y }
                    for (e in doc.els) {
                        val inside = if (e is StrokeEl) {
                            var c = 0
                            val step = max(1, e.n / 12)
                            var tot = 0
                            var i = 0
                            while (i < e.n) { tot++; if (Geo.pointInPoly(e.x(i), e.y(i), poly, pts.size)) c++; i += step }
                            c >= tot * 0.6f
                        } else {
                            val bb = e.bounds(ctx)
                            Geo.pointInPoly(bb.centerX(), bb.centerY(), poly, pts.size)
                        }
                        if (inside) selection.add(e)
                    }
                    // графики выбираются вместе с их осями
                    val axIds = selection.filterIsInstance<AxesEl>().map { it.id }.toSet()
                    for (e in doc.els) if (e is PlotEl && e.axesId in axIds && e !in selection) selection.add(e)
                }
                lasso.clear()
                host?.onStateChanged()
            }
            2, 3, 4, 5 -> {
                hud = null
                opTx?.commit(); opTx = null
                liveIds.clear()
                contentChanged()
                // заменить ссылки выделения на актуальные объекты
            }
        }
        selOp = 0
        invalidate()
    }

    // ------------------------------------------------------------------ зачёркивание = стирание

    /** Зигзаг поверх объектов стирает их (как в современных планшетных блокнотах). */
    private fun scribbleErase(s: StrokeEl): Boolean {
        if (s.n < 14) return false
        val b = s.bounds(dctx)
        val diag = hypot(b.width(), b.height())
        if (diag * scale < 24f) return false
        var len = 0f
        for (i in 1 until s.n) len += Geo.dist(s.x(i - 1), s.y(i - 1), s.x(i), s.y(i))
        if (len < diag * 3.2f) return false
        // точки через равные промежутки, считаем развороты (> ~125°)
        val step = max(diag / 14f, 2f / scale)
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
        xs.add(s.x(0)); ys.add(s.y(0))
        for (i in 1 until s.n) if (Geo.dist(xs.last(), ys.last(), s.x(i), s.y(i)) >= step) { xs.add(s.x(i)); ys.add(s.y(i)) }
        if (xs.size < 5) return false
        var reversals = 0
        for (i in 1 until xs.size - 1) {
            val ax = xs[i] - xs[i - 1]; val ay = ys[i] - ys[i - 1]
            val bx = xs[i + 1] - xs[i]; val by = ys[i + 1] - ys[i]
            val l1 = hypot(ax, ay); val l2 = hypot(bx, by)
            if (l1 < 1e-3f || l2 < 1e-3f) continue
            if ((ax * bx + ay * by) / (l1 * l2) < -0.55f) reversals++
        }
        if (reversals < 4) return false
        val ctx = dctx
        val area = RectF(b); area.inset(-b.width() * 0.08f, -b.height() * 0.08f)
        val targets = doc.els.filter { e ->
            if (e is AxesEl || e is PlotEl) return@filter false
            val eb = try { e.bounds(ctx) } catch (t: Throwable) { return@filter false }
            if (!area.contains(eb.centerX(), eb.centerY())) return@filter false
            // зачёркивание должно накрывать заметную часть объекта
            val ov = RectF()
            if (!ov.setIntersect(eb, area)) return@filter false
            val ea = max(eb.width(), 1f) * max(eb.height(), 1f)
            if (max(ov.width(), 1f) * max(ov.height(), 1f) < ea * 0.45f) return@filter false
            var hits = 0
            val tol = max(s.width, 4f / scale)
            for (i in xs.indices) if (e.hit(xs[i], ys[i], tol, ctx)) { hits++; if (hits >= 2) break }
            hits >= 2 || (hits >= 1 && eb.width() * scale < 30f && eb.height() * scale < 30f)
        }
        if (targets.isEmpty()) return false
        doc.remove(targets)
        selection.removeAll(targets.toSet())
        contentChanged()
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        host?.toast("Стёрто зачёркиванием (${targets.size}) · отменить — ↶")
        return true
    }

    // ------------------------------------------------------------------ буфер обмена объектов

    fun copySelection(cut: Boolean = false) {
        if (selection.isEmpty()) { host?.toast("Сначала выделите объекты"); return }
        val arr = org.json.JSONArray()
        val ids = selection.map { it.id }.toSet()
        // связи между выделенными объектами копируются вместе с ними
        val extra = doc.els.filter { (it is LinkEl && it.from in ids && it.to in ids || it is StringEl && it.ids.all { i -> i in ids } || it is ForcesEl && it.body in ids) && it.id !in ids }
        for (e in selection + extra) arr.put(e.toJson())
        clipboard = arr.toString()
        if (cut) deleteSelection()
        host?.toast(if (cut) "Вырезано: ${arr.length()}" else "Скопировано: ${arr.length()} — можно вставить и в другой лист")
        host?.onStateChanged()
    }

    fun paste() {
        val src = clipboard ?: run { host?.toast("Буфер пуст"); return }
        val arr = try { org.json.JSONArray(src) } catch (e: Exception) { return }
        val orig = ArrayList<El>()
        for (i in 0 until arr.length()) El.fromJson(arr.getJSONObject(i))?.let { orig.add(it) }
        if (orig.isEmpty()) return
        val map = HashMap<Long, Long>()
        val copies = orig.map { e -> e.copy(true).also { map[e.id] = it.id } }
        val tmp = Doc(); tmp.els.addAll(copies)
        val r = tmp.contentBounds(DrawCtx(tmp), null) ?: RectF()
        val c = centerWorld()
        val m = Matrix().apply { setTranslate(c.x - r.centerX(), c.y - r.centerY()) }
        for (e in copies) {
            if (e is PlotEl) map[e.axesId]?.let { e.axesId = it }
            if (e is LinkEl) { map[e.from]?.let { e.from = it }; map[e.to]?.let { e.to = it } }
            if (e is StringEl) e.ids = e.ids.map { map[it] ?: it }.toLongArray()
            if (e is ForcesEl) e.body = map[e.body] ?: e.body
            if (e.movable) e.transform(m)
        }
        doc.add(copies)
        selection.clear(); selection.addAll(copies)
        if (tool != Tool.SELECT) { prevTool = tool; tool = Tool.SELECT }
        contentChanged()
    }

    // ------------------------------------------------------------------ операции над выделением

    fun deleteSelection() {
        if (selection.isEmpty()) return
        doc.remove(selection.toList())
        selection.clear()
        contentChanged()
    }

    fun duplicateSelection() {
        if (selection.isEmpty()) return
        val map = HashMap<Long, Long>()
        val copies = ArrayList<El>()
        val m = Matrix().apply { setTranslate(30f / scale, 30f / scale) }
        val ids = selection.map { it.id }.toSet()
        val extra = doc.els.filter { it.id !in ids && (it is LinkEl && it.from in ids && it.to in ids || it is StringEl && it.ids.all { i -> i in ids } || it is ForcesEl && it.body in ids) }
        for (e in selection + extra) {
            val c = e.copy(true)
            map[e.id] = c.id
            copies.add(c)
        }
        for (c in copies) {
            if (c is PlotEl) map[c.axesId]?.let { c.axesId = it }
            if (c is LinkEl) { map[c.from]?.let { c.from = it }; map[c.to]?.let { c.to = it } }
            if (c is StringEl) c.ids = c.ids.map { map[it] ?: it }.toLongArray()
            if (c is ForcesEl) c.body = map[c.body] ?: c.body
            if (c.movable) c.transform(m)
        }
        doc.add(copies)
        selection.clear(); selection.addAll(copies)
        contentChanged()
    }

    fun recolorSelection(c: Int) {
        if (selection.isEmpty()) return
        doc.modify(selection) {
            for (e in selection) {
                e.color = if (e is TextEl && e.bg != 0) c else c
                if (e is CircleEl && e.fill != 0) e.fill = El.withAlpha(c, Color.alpha(e.fill) / 255f)
                if (e is PolyEl && e.fill != 0) e.fill = El.withAlpha(c, Color.alpha(e.fill) / 255f)
                e.invalidateCache()
            }
        }
        contentChanged()
    }

    fun rewidthSelection(k: Float) {
        if (selection.isEmpty()) return
        doc.modify(selection) {
            for (e in selection) {
                when (e) {
                    is TextEl -> e.size = (e.size * k).coerceIn(6f, 400f)
                    is TableEl -> e.size = (e.size * k).coerceIn(6f, 200f)
                    else -> e.width = (e.width * k).coerceIn(0.5f, 80f)
                }
                e.invalidateCache()
            }
        }
        contentChanged()
    }

    /** Изменить размер выделенного относительно его центра. */
    fun scaleSelection(k: Float) {
        val b = selBounds() ?: return
        val m = Matrix().apply { setScale(k, k, b.centerX(), b.centerY()) }
        val list = selection.filter { it.movable }
        if (list.isEmpty()) return
        doc.modify(list) { for (e in list) { e.transform(m); e.invalidateCache() } }
        contentChanged()
    }

    private fun selectedBodies() = selection.filterIsInstance<StampEl>().filter { it.kind in Stamps.MASSES }

    /** 0 — силы не показаны, 1 — тяжесть, опора, натяжение, 2 — ещё и трение. */
    fun forcesState(): Int {
        val id = selectedBodies().firstOrNull()?.id ?: return 0
        val f = doc.els.firstOrNull { it is ForcesEl && it.body == id } as? ForcesEl ?: return 0
        return if (f.friction) 2 else 1
    }

    /** Силы на телах по кругу: нет → mg, N, T → с трением → нет. */
    fun cycleForces() {
        val bodies = selectedBodies()
        if (bodies.isEmpty()) return
        val next = (forcesState() + 1) % 3
        val keep = selection.toList()
        val tx = doc.begin()
        for (b in bodies) {
            val f = doc.els.firstOrNull { it is ForcesEl && it.body == b.id } as? ForcesEl
            when {
                next == 0 -> if (f != null) { tx.touch(f); doc.els.remove(f) }
                f == null -> { val n = ForcesEl().also { it.body = b.id; it.friction = next == 2 }; doc.els.add(n); tx.added(n) }
                else -> { tx.touch(f); f.friction = next == 2 }
            }
        }
        tx.commit()
        selection.clear(); selection.addAll(keep.filter { k -> doc.els.any { it === k } })
        contentChanged()
    }

    /** «Нить» у выделенных тел: несколько — связать сразу, одно — начать нить от него. */
    fun stringFromSelection() {
        val ids = selection.filter { it is StampEl || it is CircleEl || it is PolyEl || it is PointEl }.sortedBy { it.bounds(dctx).centerX() }.map { it.id }
        if (ids.size >= 2) {
            doc.add(StringEl().also { it.ids = ids.toLongArray(); it.tension = stringTension }); contentChanged()
        } else if (ids.size == 1) {
            tool = Tool.STRING
            stringChain.add(ids[0])
            host?.toast("Коснитесь следующего тела")
            host?.onStateChanged()
        }
    }

    /** Рамка выделения на экране; null — нечего показывать или идёт работа пером. */
    private fun selRectScreen(): RectF? {
        if (selOp != 0 || navigating || activeTool != Tool.SELECT) return null
        val b = selBounds() ?: return null
        return RectF(sx(b.left), sy(b.top), sx(b.right), sy(b.bottom))
    }
    private var lastSelRect: RectF? = null

    fun reorderSelection(front: Boolean) {
        if (selection.isEmpty()) return
        doc.reorder(selection.toList(), front)
        refreshSelectionRefs()
        contentChanged()
    }

    private fun refreshSelectionRefs() {
        val ids = selection.map { it.id }.toSet()
        selection.clear(); selection.addAll(doc.els.filter { it.id in ids })
    }

    fun selectAll() {
        select(doc.els.toList())
    }

    /** Добавить элемент в центр видимой области. */
    fun addAtCenter(e: El, select: Boolean = false) {
        doc.add(e)
        if (select) { selection.clear(); selection.add(e) }
        contentChanged()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        handler.removeCallbacksAndMessages(null)
    }

    /** Миниатюра документа для списка листов. */
    fun thumbnail(): Bitmap? {
        return try {
            val bmp = Exporter.png(doc, null, 1f, true, false)
            val s = 360f / max(bmp.width, bmp.height)
            val t = Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * s).toInt()), max(1, (bmp.height * s).toInt()), true)
            if (t !== bmp) bmp.recycle()
            t
        } catch (e: Throwable) { null }
    }

    companion object {
        val SHAPES = listOf(
            "Прямоугольник", "Квадрат", "Равнобедренный треугольник", "Прямоугольный треугольник", "Параллелограмм",
            "Равнобедренная трапеция", "Многоугольник по точкам", "Шестиугольник", "Равносторонний треугольник", "Ромб",
            "Пятиугольник", "Прямоугольная трапеция", "Восьмиугольник", "Дельтоид"
        )
        const val SHAPE_POLY = 6
        /** Фигуры, которые строятся в квадратной рамке (правильные). */
        private val REGULAR = setOf(1, 7, 8, 10, 12)

        /** Вершины фигуры, вписанной в рамку от (x1, y1) до (x2, y2). */
        fun shapePts(mode: Int, x1: Float, y1: Float, x2: Float, y2: Float): FloatArray {
            var bx = x2; var by = y2
            if (mode in REGULAR) {
                val s = max(abs(x2 - x1), abs(y2 - y1))
                bx = x1 + s * (if (x2 >= x1) 1 else -1); by = y1 + s * (if (y2 >= y1) 1 else -1)
            }
            val l = min(x1, bx); val r = max(x1, bx); val t = min(y1, by); val b = max(y1, by)
            val cx = (l + r) / 2; val cy = (t + b) / 2
            fun regular(n: Int, startDeg: Double): FloatArray {
                val rr = min(r - l, b - t) / 2
                return FloatArray(n * 2) { i -> val a = Math.toRadians(startDeg) + (i / 2) * 2 * PI / n; if (i % 2 == 0) cx + (rr * cos(a)).toFloat() else cy + (rr * sin(a)).toFloat() }
            }
            return when (mode) {
                0, 1 -> floatArrayOf(l, t, r, t, r, b, l, b)
                2 -> floatArrayOf(cx, t, r, b, l, b)
                3 -> floatArrayOf(l, t, l, b, r, b)
                4 -> { val k = (r - l) * 0.25f; floatArrayOf(l + k, t, r, t, r - k, b, l, b) }
                5 -> { val k = (r - l) * 0.22f; floatArrayOf(l + k, t, r - k, t, r, b, l, b) }
                7 -> regular(6, -90.0)
                8 -> { val side = r - l; val h = side * sqrt(3f) / 2; floatArrayOf(cx, b - h, r, b, l, b) }
                9 -> floatArrayOf(cx, t, r, cy, cx, b, l, cy)
                10 -> regular(5, -90.0)
                11 -> floatArrayOf(l, t, l + (r - l) * 0.6f, t, r, b, l, b)
                12 -> regular(8, -112.5)
                13 -> floatArrayOf(cx, t, r, t + (b - t) * 0.35f, cx, b, l, t + (b - t) * 0.35f)
                else -> floatArrayOf(l, t, r, t, r, b, l, b)
            }
        }

        /** Буфер объектов общий для всех листов. */
        var clipboard: String? = null
        const val MIN_SCALE = 0.08f
        const val MAX_SCALE = 12f
    }
}
