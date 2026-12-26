package com.paintphymath

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity(), CanvasView.Host {

    lateinit var prefs: Prefs
    lateinit var store: DocStore
    lateinit var canvas: CanvasView
    private lateinit var root: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var row1: FrameLayout
    private lateinit var row2: FrameLayout
    private lateinit var middle: View
    private lateinit var titleView: TextView
    private lateinit var undoBtn: Glyph
    private lateinit var redoBtn: Glyph
    private lateinit var penBtn: Glyph
    private lateinit var stripHolder: FrameLayout
    private lateinit var strip: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var pagesRow: LinearLayout
    private lateinit var zoomChip: TextView
    private lateinit var graph: GraphCard
    private val toolButtons = LinkedHashMap<String, Glyph>()
    private val subjectButtons = LinkedHashMap<String, TextView>()
    /** Открытая вкладка предмета: matan, angem, phys или null. */
    private var subject: String? = null
    private var vectorTab = false
    private var lineTabMode = 0
    private var lastTool = Tool.PEN
    private var lastTab: String? = null
    private var lastSelKey = ""
    private var lastPlotSel = 0L
    private var selRect: RectF? = null
    private var barH = 45f
    private val handler = Handler(Looper.getMainLooper())
    private var uiHidden = false
    var learningKey = false
    private var passivePen: String? = null
    private var activePen: String? = null
    val penName get() = activePen ?: passivePen
    private var lastStripKey = ""

    private val saveRun = Runnable { saveNow(false) }

    // ------------------------------------------------------------------ жизненный цикл

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        store = DocStore(this)
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        val doc = prefs.lastDoc.takeIf { it.isNotEmpty() }?.let { store.load(it) } ?: store.list().firstOrNull()?.let { store.load(it.id) } ?: Doc()
        openDoc(doc)
        detectPens()
        (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = detectPens(true)
            override fun onInputDeviceRemoved(id: Int) = detectPens(false)
            override fun onInputDeviceChanged(id: Int) = detectPens(false)
        }, handler)
    }

    override fun onPause() {
        super.onPause()
        saveNow(true)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
    }

    fun openDoc(doc: Doc) {
        if (canvas.doc !== doc) graph.hide()
        doc.onChanged = { scheduleSave() }
        canvas.doc = doc
        prefs.lastDoc = doc.id
        titleView.text = doc.name
        if (doc.els.isEmpty() && doc.viewTx == 0f && doc.viewTy == 0f) canvas.post { canvas.resetZoom(); canvas.fitAll() }
        buildPages()
        refreshUi()
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveRun)
        handler.postDelayed(saveRun, 1500)
    }

    fun saveNow(withThumb: Boolean) {
        handler.removeCallbacks(saveRun)
        val d = canvas.doc
        if (!d.dirty && !withThumb) return
        if (d.els.isEmpty() && !d.dirty) return
        try {
            if (withThumb) store.save(d, canvas.thumbnail()) else store.saveAsync(d)
        } catch (e: Exception) {
            toast("Не удалось сохранить: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ построение интерфейса

    private fun dp(v: Float) = Ui.dp(this, v)
    private fun dpi(v: Float) = Ui.dpi(this, v)

    fun lightBars(w: android.view.Window) {
        w.statusBarColor = Color.WHITE
        @Suppress("DEPRECATION")
        var f = w.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (Build.VERSION.SDK_INT >= 27) { w.navigationBarColor = Color.WHITE; f = f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR }
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = f
    }

    private fun card() = Ui.round(Color.WHITE, dp(14f), dpi(1f), Ui.SEP)

    private fun barIcon(d: String, hint: String, w: Float = 40f, act: (View) -> Unit) = Glyph(this, d, Ui.TEXT).apply {
        background = Ui.ripple(null, dp(9f))
        layoutParams = LinearLayout.LayoutParams(dpi(w), dpi(38f))
        isClickable = true
        setOnClickListener { act(it) }
    }.withHint(hint)

    private fun buildUi() {
        lightBars(window)
        root = FrameLayout(this)
        root.setBackgroundColor(Color.WHITE)
        root.isFocusableInTouchMode = true
        canvas = CanvasView(this, prefs)
        canvas.host = this
        root.addView(canvas, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))

        // режимы выбранного инструмента
        strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(4f), dpi(4f), dpi(4f), dpi(4f)) }
        stripHolder = FrameLayout(this).apply {
            background = card(); elevation = dp(4f); clipToOutline = true
            addView(Ui.hscroll(this@MainActivity, strip))
        }
        root.addView(stripHolder, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        graph = GraphCard(this)
        root.addView(graph, FrameLayout.LayoutParams(dpi(232f), Ui.WRAP))

        // действия у выделенного предмета
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.round(Color.WHITE, dp(12f), dpi(1f), Ui.SEP); elevation = dp(5f)
            setPadding(dpi(3f), 0, dpi(3f), 0)
            visibility = View.GONE
        }
        root.addView(selBar, FrameLayout.LayoutParams(Ui.WRAP, dpi(40f), Gravity.TOP or Gravity.START))

        // страницы и масштаб
        pagesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.round(Color.WHITE, dp(10f), dpi(1f), Ui.SEP) }
        root.addView(pagesRow, FrameLayout.LayoutParams(Ui.WRAP, dpi(36f), Gravity.BOTTOM or Gravity.START).apply { setMargins(dpi(12f), 0, 0, dpi(12f)) })
        zoomChip = Ui.text(this, "100%", 13f, Ui.MUTED).apply {
            background = Ui.ripple(Ui.round(Color.WHITE, dp(10f), dpi(1f), Ui.SEP), dp(10f))
            gravity = Gravity.CENTER
            setPadding(dpi(12f), 0, dpi(12f), 0)
            setOnClickListener { zoomMenu() }
        }
        root.addView(zoomChip, FrameLayout.LayoutParams(Ui.WRAP, dpi(36f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dpi(12f), dpi(12f)) })

        // верхняя строка
        bar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); isClickable = true }
        row1 = FrameLayout(this)
        row2 = FrameLayout(this)
        val left = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        left.addView(barIcon(Modes.BACK, "Все записи", 38f) { showDocs() })
        titleView = Ui.text(this, "", 14f, Ui.TEXT).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dpi(2f), dpi(9f), dpi(8f), dpi(9f))
            setOnClickListener { renameDoc() }
        }.withHint("Переименовать")
        left.addView(titleView)
        row1.addView(left, FrameLayout.LayoutParams(Ui.WRAP, Ui.MATCH, Gravity.START))

        val mid = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(4f), 0, dpi(4f), 0) }
        for (m in Modes.TOOLS) {
            val b = barIcon(m.d, m.title, 42f) { pickTool(m.id) }
            mid.addView(b); toolButtons[m.id] = b
        }
        mid.addView(Ui.vsep(this))
        for ((id, name) in Modes.SUBJECTS) {
            val b = Ui.text(this, name, 14f, Ui.TEXT).apply {
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
                setPadding(dpi(11f), 0, dpi(11f), 0)
                isClickable = true
                setOnClickListener { pickSubject(id) }
            }
            mid.addView(b, LinearLayout.LayoutParams(Ui.WRAP, dpi(38f)))
            subjectButtons[id] = b
        }
        middle = Ui.hscroll(this, mid)

        val right = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dpi(6f), 0) }
        undoBtn = barIcon(Modes.UNDO, "Отменить (удерживайте — быстро)", 38f) { undo() }
        redoBtn = barIcon(Modes.REDO, "Вернуть", 38f) { redo() }
        Ui.repeatOnHold(undoBtn) { undo() }
        Ui.repeatOnHold(redoBtn) { redo() }
        right.addView(undoBtn); right.addView(redoBtn); right.addView(Ui.vsep(this))
        right.addView(barIcon(Modes.PAPER, "Бумага", 38f) { Popovers.paper(this, it) })
        penBtn = barIcon(Modes.PEN, "Перо и рука", 38f) { Popovers.pen(this, it) }
        right.addView(penBtn)
        right.addView(barIcon(Modes.SAVE, "Сохранить: PNG, SVG, PDF", 38f) { Popovers.save(this, it) })
        row1.addView(right, FrameLayout.LayoutParams(Ui.WRAP, Ui.MATCH, Gravity.END))

        bar.addView(row1, LinearLayout.LayoutParams(Ui.MATCH, dpi(44f)))
        bar.addView(row2, LinearLayout.LayoutParams(Ui.MATCH, dpi(44f)))
        bar.addView(View(this).apply { setBackgroundColor(Ui.SEP) }, LinearLayout.LayoutParams(Ui.MATCH, dpi(1f)))
        root.addView(bar, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.TOP))

        setContentView(root)
        layoutBars()
        root.requestFocus()
    }

    /** На широком экране всё в одной строке, на узком инструменты уходят во вторую. */
    private fun layoutBars() {
        val wide = resources.configuration.screenWidthDp >= 1000
        (middle.parent as? android.view.ViewGroup)?.removeView(middle)
        (if (wide) row1 else row2).addView(middle, FrameLayout.LayoutParams(Ui.WRAP, Ui.MATCH, Gravity.CENTER_HORIZONTAL))
        row2.visibility = if (wide) View.GONE else View.VISIBLE
        titleView.maxWidth = if (wide) dpi((resources.configuration.screenWidthDp / 2f - 330f).coerceIn(90f, 260f)) else dpi((resources.configuration.screenWidthDp - 270f).coerceAtLeast(60f))
        barH = if (wide) 45f else 89f
        canvas.insetTop = if (uiHidden) 0f else dp(barH + 64f)
        (stripHolder.layoutParams as FrameLayout.LayoutParams).setMargins(dpi(10f), dpi(barH + 7f), dpi(10f), 0)
        applyHandedness()
        root.requestLayout()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutBars()
        refreshUi()
    }

    fun applyHandedness() {
        graph.layoutParams = FrameLayout.LayoutParams(dpi(232f), Ui.WRAP, Gravity.TOP or (if (prefs.leftHanded) Gravity.START else Gravity.END)).apply { setMargins(dpi(12f), dpi(barH + 76f), dpi(12f), 0) }
    }

    private fun toggleUi() {
        uiHidden = !uiHidden
        val v = if (uiHidden) View.GONE else View.VISIBLE
        bar.visibility = v; pagesRow.visibility = v
        canvas.insetTop = if (uiHidden) 0f else dp(barH + 64f)
        if (uiHidden) graph.hide()
        refreshUi()
    }

    private fun zoomText() = (if (prefs.canvasLock) "🔒 " else "") + "${(canvas.scale * 100).toInt()}%"

    private fun zoomMenu() {
        if (uiHidden) { toggleUi(); return }
        val items = ArrayList<Pair<String, () -> Unit>>()
        items.add("Показать всё" to { canvas.fitAll() })
        items.add("100%" to { canvas.resetZoom() })
        if (canvas.selection.isNotEmpty()) items.add("Показать выделенное" to { canvas.fitAll(canvas.selection) })
        items.add("Скрыть панели" to { toggleUi() })
        items.add((if (prefs.canvasLock) "Открепить лист" else "Закрепить лист") to { canvas.performAction(Prefs.A_LOCK, false) })
        items.add("Очистить страницу…" to { confirmClear() })
        Popovers.menu(this, zoomChip, 210f, items)
    }

    private fun undo() { graph.commit(); canvas.undo(); graph.refresh(true) }
    private fun redo() { graph.commit(); canvas.redo(); graph.refresh(true) }

    // ------------------------------------------------------------------ страницы

    private fun buildPages() {
        pagesRow.removeAllViews()
        val ids = store.pages(canvas.doc.id)
        ids.forEachIndexed { i, id ->
            val on = id == canvas.doc.id
            pagesRow.addView(Ui.text(this, "${i + 1}", 14f, if (on) Ui.ACCENT else Ui.MUTED, on).apply {
                gravity = Gravity.CENTER
                background = Ui.ripple(null, dp(10f))
                setOnClickListener { if (!on) openDocById(id) }
                setOnLongClickListener { deletePage(id, i + 1); true }
            }.withHint("Страница ${i + 1}"), LinearLayout.LayoutParams(dpi(34f), Ui.MATCH))
        }
        pagesRow.addView(Ui.text(this, "+", 17f, Ui.MUTED).apply { gravity = Gravity.CENTER; background = Ui.ripple(null, dp(10f)); setOnClickListener { addPage() } }.withHint("Новая страница"), LinearLayout.LayoutParams(dpi(36f), Ui.MATCH))
    }

    private fun addPage() {
        saveNow(true)
        val cur = canvas.doc
        store.save(cur, null)
        val d = Doc(store.newPageId(cur.id), cur.name)
        d.paper = cur.paper; d.paperColor = cur.paperColor
        store.save(d, null)
        openDoc(d)
    }

    private fun deletePage(id: String, n: Int) {
        if (store.pages(id).size < 2) { confirmClear(); return }
        AlertDialog.Builder(this).setTitle("Удалить страницу $n?").setMessage("Её нельзя будет вернуть.")
            .setPositiveButton("Удалить") { _, _ ->
                graph.hide()
                saveNow(true)
                store.save(canvas.doc, null)
                val cur = canvas.doc.id
                val next = store.deletePage(id)
                // текущая страница могла исчезнуть или переехать на место первой
                val open = if (cur in store.pages(id) && cur != id) cur else next ?: store.base(id)
                store.load(open)?.let { openDoc(it) }
            }.setNegativeButton("Отмена", null).show()
    }

    // ------------------------------------------------------------------ выбор инструментов

    /** Вкладка, которой принадлежит текущий инструмент (null — общий инструмент из верхней строки). */
    private fun ownerOf(t: Tool): String? = when (t) {
        Tool.STAMP -> if (Stamps.def(canvas.stampKind).cat == "Стереометрия") "angem" else "phys"
        Tool.STRING, Tool.LINK -> "phys"
        Tool.POINT, Tool.ANGLE, Tool.AXES -> "angem"
        Tool.LINE -> if (canvas.lineMode == 6) "phys" else if (vectorTab && canvas.lineMode == 2) "angem" else null
        else -> null
    }

    private fun toolKey(t: Tool) = if (ownerOf(t) != null) null else when (t) {
        Tool.PEN, Tool.PENCIL -> "pen"; Tool.MARKER -> "marker"; Tool.ERASER -> "eraser"; Tool.SELECT -> "select"
        Tool.LINE -> "line"; Tool.CIRCLE -> "circle"; Tool.SHAPE -> "shape"; Tool.TEXT -> "text"
        else -> null
    }

    private fun pickTool(id: String) {
        val t = when (id) {
            "pen" -> if (canvas.tool == Tool.PENCIL) Tool.PENCIL else Tool.PEN
            "marker" -> Tool.MARKER; "eraser" -> Tool.ERASER; "select" -> Tool.SELECT; "line" -> Tool.LINE
            "circle" -> Tool.CIRCLE; "shape" -> Tool.SHAPE; else -> Tool.TEXT
        }
        selectTool(t)
    }

    fun selectTool(t: Tool) {
        if (t == Tool.LINE) { vectorTab = false; canvas.lineMode = lineTabMode }
        canvas.tempTool = null
        subject = null
        canvas.tool = t
        subject = ownerOf(t)
        lastTool = t
        refreshUi()
    }

    private fun pickSubject(id: String) {
        val own = ownerOf(canvas.tool)
        if (subject == id && own == null) { subject = null; refreshUi(); return }
        subject = id
        prefs.section = Modes.SUBJECTS.indexOfFirst { it.first == id }
        if (own != null && own != id) { canvas.tool = Tool.PEN; lastTool = Tool.PEN }
        refreshUi()
    }

    fun pickStamp(kind: String) {
        canvas.stampKind = kind
        useTool(Tool.STAMP)
    }

    private fun useTool(t: Tool) {
        canvas.tempTool = null
        canvas.tool = t
        lastTool = t
        ownerOf(t)?.let { subject = it }
        refreshUi()
    }

    private fun useLine(mode: Int, vector: Boolean) { vectorTab = vector; canvas.lineMode = mode; useTool(Tool.LINE) }

    private val lineIds = mapOf("seg" to 0, "arr1" to 1, "arrow" to 2, "dash" to 3, "ray" to 4)
    private val circleIds = mapOf("c" to 0, "d" to 1, "e" to 2, "p3" to 3, "arc" to 4)
    private val shapeIds = mapOf("rect" to 0, "sq" to 1, "tri" to 2, "rt" to 3, "par" to 4, "rh" to 9, "tr" to 5, "hex" to 7)
    private val textIds = mapOf("f" to 0, "t" to 1, "given" to 2, "abc" to 3, "note" to 4)
    private val stampIds = mapOf("block" to "block", "weight" to "weight", "ball" to "ball", "pul" to "pulley", "spr" to "spring", "inc" to "incline", "gr" to "ground", "ceil" to "ceiling", "wall" to "wall")

    private fun isOn(tab: String, id: String): Boolean = when (tab) {
        "select" -> id == (if (canvas.selectMode == 0) "lasso" else "frame")
        "eraser" -> id == (if (canvas.eraserMode == 0) "obj" else "part")
        "line" -> when (id) { "ruler" -> canvas.rulerVisible; "prot" -> canvas.protractorVisible; else -> lineIds[id] == canvas.lineMode }
        "circle" -> circleIds[id] == canvas.circleMode
        "shape" -> if (id == "more") canvas.shapeMode !in shapeIds.values else shapeIds[id] == canvas.shapeMode
        "text" -> textIds[id] == canvas.textMode
        "angem" -> when (id) {
            "axes" -> canvas.tool == Tool.AXES; "pt" -> canvas.tool == Tool.POINT; "ang" -> canvas.tool == Tool.ANGLE
            "arrow" -> canvas.tool == Tool.LINE && ownerOf(Tool.LINE) == "angem"
            "solid" -> canvas.tool == Tool.STAMP && ownerOf(Tool.STAMP) == "angem"
            else -> false
        }
        "phys" -> when (id) {
            "str" -> canvas.tool == Tool.STRING; "link" -> canvas.tool == Tool.LINK
            "force" -> canvas.tool == Tool.LINE && canvas.lineMode == 6
            "el" -> canvas.tool == Tool.STAMP && Stamps.def(canvas.stampKind).cat == "Электричество"
            "opt" -> canvas.tool == Tool.STAMP && Stamps.def(canvas.stampKind).cat == "Оптика"
            "more" -> canvas.tool == Tool.STAMP && ownerOf(Tool.STAMP) == "phys" && canvas.stampKind !in stampIds.values && Stamps.def(canvas.stampKind).cat !in listOf("Электричество", "Оптика")
            else -> canvas.tool == Tool.STAMP && stampIds[id] == canvas.stampKind
        }
        else -> false
    }

    private fun pickMode(tab: String, id: String, v: View) {
        val c = canvas.centerWorld()
        when (tab) {
            "select" -> if (id == "all") canvas.selectAll() else canvas.selectMode = if (id == "lasso") 0 else 1
            "eraser" -> canvas.eraserMode = if (id == "obj") 0 else 1
            "line" -> when (id) {
                "ruler" -> canvas.rulerVisible = !canvas.rulerVisible
                "prot" -> canvas.protractorVisible = !canvas.protractorVisible
                else -> { lineTabMode = lineIds[id]!!; canvas.lineMode = lineTabMode }
            }
            "circle" -> canvas.circleMode = circleIds[id]!!
            "shape" -> if (id == "more") { Popovers.shapes(this, v); return } else canvas.shapeMode = shapeIds[id]!!
            "text" -> if (id == "img") { pickImage(); return } else canvas.textMode = textIds[id]!!
            "matan" -> {
                when (id) {
                    "graph" -> newGraph()
                    "tan" -> { currentGraph(); graph.enableTangent() }
                    "area" -> { currentGraph(); graph.enableArea() }
                    "ser" -> Dialogs.series(this)
                    "lim" -> formulaDraft("\\lim_{x\\to } ", 10)
                    "int" -> formulaDraft("\\int_{}^{}  dx", 6)
                    "field" -> Dialogs.plot(this, PlotEl.SLOPE)
                    "tab" -> Dialogs.valueTable(this)
                    "ref" -> Dialogs.formulas(this, 0)
                    "kinds" -> Popovers.menu(this, v, 270f, listOf(
                        "Кривая x(t), y(t)" to { Dialogs.plot(this, PlotEl.PARAM) }, "Кривая r(φ)" to { Dialogs.plot(this, PlotEl.POLAR) },
                        "Векторное поле" to { Dialogs.plot(this, PlotEl.VFIELD) }, "Точки опыта и линия по ним" to { Dialogs.plot(this, PlotEl.DATA) },
                        "Пустая таблица" to { Dialogs.table(this, null) }))
                }
                return
            }
            "angem" -> when (id) {
                "axes" -> useTool(Tool.AXES); "pt" -> useTool(Tool.POINT); "ang" -> useTool(Tool.ANGLE); "arrow" -> useLine(2, true)
                "mat" -> Dialogs.matrix(this); "sys" -> Dialogs.matrix(this, "sys"); "det" -> Dialogs.matrix(this, "det")
                "map" -> Dialogs.plot(this, PlotEl.LINMAP); "solid" -> Popovers.stamps(this, v, listOf("Стереометрия"))
            }
            "phys" -> when (id) {
                "str" -> useTool(Tool.STRING); "link" -> useTool(Tool.LINK); "force" -> useLine(6, false)
                "at" -> Popovers.schemes(this, v); "el" -> Popovers.stamps(this, v, listOf("Электричество")); "opt" -> Popovers.stamps(this, v, listOf("Оптика"))
                "const" -> Popovers.menu(this, v, 210f, listOf("Константы" to { Dialogs.constants(this) }, "Формулы физики" to { Dialogs.formulas(this, Dialogs.FORMULAS.size - 1) }))
                "more" -> Popovers.stamps(this, v, listOf("Опоры и блоки", "Тела", "Механика"))
                else -> pickStamp(stampIds[id]!!)
            }
        }
        canvas.invalidate()
        refreshUi()
    }

    private fun formulaDraft(s: String, cursor: Int) {
        val c = canvas.centerWorld()
        Dialogs.text(this, c.x, c.y, TextEl().also { it.id = -1L; it.mode = 1; it.size = 26f; it.text = s }, cursor)
    }

    private fun newGraph() {
        val n = canvas.doc.els.count { it is PlotEl }
        val p = PlotEl().also { it.e1 = "x^2"; it.color = Dialogs.PLOT_COLORS[n % Dialogs.PLOT_COLORS.size] }
        p.axesId = Dialogs.chooseAxes(this, p).id
        canvas.doc.add(p); canvas.contentChanged()
        graph.open(p, true)
    }

    /** График для касательной и площади: выбранный, открытый или последний; если нет — новый. */
    private fun currentGraph() {
        if (graph.isOpen) return
        val p = (canvas.selection.firstOrNull { it is PlotEl && it.kind == PlotEl.FX } ?: canvas.doc.els.lastOrNull { it is PlotEl && it.kind == PlotEl.FX }) as? PlotEl
        if (p != null) graph.open(p) else newGraph()
    }

    // ------------------------------------------------------------------ обновление интерфейса

    private fun refreshUi() {
        if (!::bar.isInitialized) return
        val key = toolKey(canvas.activeTool)
        for ((id, b) in toolButtons) highlight(b, id == key)
        for ((id, b) in subjectButtons) if ((b.tag == true) != (id == subject)) {
            val on = id == subject
            b.tag = on
            b.setTextColor(if (on) Ui.ACCENT else Ui.TEXT)
            b.background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, dp(9f)) else null, dp(9f))
        }
        undoBtn.alpha = if (canvas.doc.canUndo) 1f else 0.35f
        redoBtn.alpha = if (canvas.doc.canRedo) 1f else 0.35f
        zoomChip.text = if (uiHidden) "Показать панели" else zoomText()
        rebuildStrip()
        rebuildSelBar()
    }

    private fun highlight(b: Glyph, on: Boolean) {
        if ((b.tag == true) == on) return
        b.tag = on
        b.tint = if (on) Ui.ACCENT else Ui.TEXT
        b.background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, dp(9f)) else null, dp(9f))
        b.invalidate()
    }

    private fun rebuildStrip() {
        val t = canvas.activeTool
        val tab = subject ?: toolKey(t)
        val key = "$tab|$t|${canvas.colorOf(t)}|${canvas.widthOf(t)}|${canvas.lineMode}|$vectorTab|${canvas.circleMode}|${canvas.shapeMode}|${canvas.eraserMode}|" +
            "${canvas.selectMode}|${canvas.shapeFill}|${canvas.circleShowRadius}|${canvas.stampKind}|${canvas.textMode}|${canvas.doc.paperColor}|" +
            "${canvas.protractorVisible}|${canvas.rulerVisible}|${CanvasView.clipboard != null}|${canvas.stringChain.size}|${canvas.stringTension}|$uiHidden"
        if (key == lastStripKey) return
        val sameTab = tab == lastTab
        lastStripKey = key; lastTab = tab
        val scroll = strip.parent as android.widget.HorizontalScrollView
        val keep = scroll.scrollX
        strip.removeAllViews()
        for (m in Modes.MODES[tab] ?: emptyList()) {
            val on = isOn(tab!!, m.id)
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                minimumWidth = dpi(56f)
                setPadding(dpi(5f), dpi(3f), dpi(5f), dpi(3f))
                background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, dp(10f)) else null, dp(10f))
                isClickable = true
                contentDescription = m.title
                setOnClickListener { pickMode(tab, m.id, it) }
            }
            val fg = if (on) Ui.ACCENT else Ui.TEXT
            tile.addView(Glyph(this, m.d, if (m.id == "force") Ui.FORCE else fg, 64f, 48f, 29f, 3.6f), LinearLayout.LayoutParams(dpi(30f), dpi(23f)))
            tile.addView(Ui.text(this, m.title, 12f, fg).apply { maxLines = 1; gravity = Gravity.CENTER; setPadding(dpi(1f), 0, dpi(1f), 0) }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
            strip.addView(tile, LinearLayout.LayoutParams(Ui.WRAP, dpi(48f)))
        }
        fun chip(s: String, on: Boolean, act: () -> Unit) = strip.addView(Ui.chip(this, s, on) { act(); refreshUi() })
        when (tab) {
            "pen" -> { ink(t); sep(); chip("Карандаш", t == Tool.PENCIL) { selectTool(if (canvas.tool == Tool.PENCIL) Tool.PEN else Tool.PENCIL) } }
            "marker", "line" -> ink(t)
            "circle" -> { ink(t); sep(); chip("Заливка", canvas.shapeFill) { canvas.shapeFill = !canvas.shapeFill }; chip("Радиус", canvas.circleShowRadius) { canvas.circleShowRadius = !canvas.circleShowRadius } }
            "shape" -> {
                ink(t); sep(); chip("Заливка", canvas.shapeFill) { canvas.shapeFill = !canvas.shapeFill }
                if (canvas.shapeMode == CanvasView.SHAPE_POLY) chip("Замкнуть", false) { canvas.finishPolygon(true) }
            }
            "eraser" -> { sep(); for (s in listOf(16f, 32f, 60f)) width(t, s, s * 0.3f, true) }
            "select" -> if (CanvasView.clipboard != null) { sep(); chip("Вставить", false) { canvas.paste() } }
            "text" -> { sep(); colors(t) }
            "angem" -> if (t == Tool.POINT || t == Tool.ANGLE || t == Tool.LINE) { sep(); colors(t) }
            "phys" -> if (t == Tool.STRING) {
                sep(); chip("Стрелки T", canvas.stringTension.isNotEmpty()) { canvas.stringTension = if (canvas.stringTension.isEmpty()) "T" else "" }
                if (canvas.stringChain.size >= 2) chip("Готово", true) { canvas.finishString() }
            }
        }
        stripHolder.visibility = if (strip.childCount == 0 || uiHidden) View.GONE else View.VISIBLE
        if (sameTab) scroll.post { scroll.scrollX = keep } else scroll.scrollX = 0
    }

    private fun sep() { if (strip.childCount > 0) strip.addView(Ui.vsep(this)) }

    private fun ink(t: Tool) { sep(); colors(t); strip.addView(Ui.vsep(this)); widths(t) }

    fun palette(t: Tool) = if (t == Tool.MARKER) MARKER_COLORS else if (Paper.isDark(canvas.doc.paperColor)) DARK_COLORS else PEN_COLORS

    private fun colors(t: Tool) {
        val cur = canvas.colorOf(t)
        val pal = palette(t)
        for (c in if (cur in pal) pal else pal + cur) strip.addView(Ui.Swatch(this, c, c == cur).apply { setOnClickListener { canvas.setColor(t, c) } }, LinearLayout.LayoutParams(dpi(32f), dpi(44f)))
        strip.addView(Ui.iconButton(this, "palette", Ui.MUTED, 36f) { Dialogs.colorPicker(this, cur) { c -> canvas.setColor(t, c) } }.withHint("Другой цвет"))
    }

    private fun widths(t: Tool) {
        val presets = when (t) {
            Tool.MARKER -> listOf(12f, 22f, 36f); Tool.PENCIL -> listOf(1.2f, 2f, 3.5f); Tool.PEN -> listOf(1.8f, 3.2f, 6f); else -> listOf(1.4f, 2.4f, 4f)
        }
        val cur = canvas.widthOf(t)
        presets.forEachIndexed { i, w -> width(t, w, listOf(1.5f, 3f, 5f)[i], false) }
        if (cur !in presets) width(t, cur, 3f, false)
    }

    private fun width(t: Tool, w: Float, show: Float, round: Boolean) {
        val v = Ui.WidthMark(this, show, canvas.widthOf(t) == w, round)
        v.setOnClickListener { canvas.setWidth(t, w) }
        v.setOnLongClickListener { Dialogs.widthPicker(this, t); true }
        strip.addView(v.withHint(if (round) "Размер ластика" else "Толщина (удерживайте — точно)"), LinearLayout.LayoutParams(dpi(34f), dpi(40f)))
    }

    // ------------------------------------------------------------------ действия у предмета

    private fun rebuildSelBar() {
        val s = canvas.selection
        val key = s.joinToString(",") { "${it.id}" } + "|${canvas.forcesState()}|$uiHidden"
        if (key != lastSelKey) {
            lastSelKey = key
            selBar.removeAllViews()
            fun b(name: String, color: Int = Ui.TEXT, act: (View) -> Unit) = selBar.addView(Ui.text(this, name, 14f, color).apply {
                gravity = Gravity.CENTER
                setPadding(dpi(11f), 0, dpi(11f), 0)
                background = Ui.ripple(null, dp(9f))
                isClickable = true
                setOnClickListener { act(it) }
            }, LinearLayout.LayoutParams(Ui.WRAP, dpi(34f)))
            val one = s.singleOrNull()
            val bodies = s.any { it is StampEl && it.kind in Stamps.MASSES }
            if (bodies) b(listOf("Силы", "Силы", "Силы + трение")[canvas.forcesState()], if (canvas.forcesState() > 0) Ui.FORCE else Ui.TEXT) { canvas.cycleForces() }
            if (bodies || s.count { it is StampEl } >= 2) b("Нить") { canvas.stringFromSelection() }
            when (one) {
                null, is StrokeEl, is ImageEl, is ForcesEl -> {}
                is StampEl, is PointEl, is PolyEl, is LineEl, is CircleEl, is AngleEl -> b("Имя") { requestEdit(one) }
                else -> b("Изменить") { requestEdit(one) }
            }
            if (s.any { it.movable }) b("Размер") { Popovers.style(this, it) } else if (s.isNotEmpty()) b("Вид") { Popovers.style(this, it) }
            if (s.count { it !is LinkEl } == 2 && !bodies) b("Связать") { linkSelection() }
            b("Копия") { canvas.duplicateSelection() }
            b("Удалить") { canvas.deleteSelection() }
            b("⋯") {
                Popovers.menu(this, it, 220f, listOf(
                    "Скопировать" to { canvas.copySelection() }, "Вырезать" to { canvas.copySelection(true) },
                    "На передний план" to { canvas.reorderSelection(true) }, "На задний план" to { canvas.reorderSelection(false) },
                    "Сохранить картинкой…" to { Popovers.save(this, selBar, true) }))
            }
        }
        placeSelBar()
    }

    override fun onSelectionRect(r: RectF?) { selRect = r; placeSelBar() }

    private fun placeSelBar() {
        val r = selRect
        if (r == null || uiHidden || canvas.selection.isEmpty()) { if (selBar.visibility != View.GONE) selBar.visibility = View.GONE; return }
        selBar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = selBar.measuredWidth; val h = dpi(40f)
        val minY = dpi(barH + 74f).toFloat(); val maxY = (canvas.height - h - dpi(54f)).toFloat()
        // над предметом (выше ручки поворота), а если места нет — под ним
        var y = r.top - dp(52f) - h
        if (y < minY) y = r.bottom + dp(16f)
        if (y > maxY) y = maxY
        selBar.translationX = (r.centerX() - w / 2f).coerceIn(dp(8f), max(dp(8f), canvas.width - w - dp(8f)))
        selBar.translationY = y
        selBar.visibility = View.VISIBLE
    }

    fun setPaperColor(c: Int) {
        val wasDark = Paper.isDark(canvas.doc.paperColor)
        canvas.doc.paperColor = c; canvas.doc.touch(); canvas.invalidateCache()
        if (Paper.isDark(c) != wasDark) {
            val ink = if (Paper.isDark(c)) Color.WHITE else Ui.TEXT
            for (t in listOf(Tool.PEN, Tool.PENCIL, Tool.LINE, Tool.CIRCLE, Tool.SHAPE, Tool.TEXT, Tool.POINT, Tool.ANGLE, Tool.LINK, Tool.STAMP, Tool.AXES)) canvas.setColor(t, ink)
        }
        refreshUi()
    }

    fun dropFocus() {
        root.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(root.windowToken, 0)
    }

    fun showKeyboard(v: View) {
        v.post { (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(v, 0) }
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && currentFocus is android.widget.EditText) {
            val at = IntArray(2).also { graph.getLocationInWindow(it) }
            if (!graph.isOpen || e.x < at[0] || e.x > at[0] + graph.width || e.y < at[1] || e.y > at[1] + graph.height) dropFocus()
        }
        return super.dispatchTouchEvent(e)
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle("Очистить лист?").setMessage("Все объекты будут удалены (можно отменить).")
            .setPositiveButton("Очистить") { _, _ -> canvas.doc.remove(canvas.doc.els.toList()); canvas.selection.clear(); canvas.contentChanged() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun linkSelection() {
        val s = canvas.selection.filter { it !is LinkEl }
        if (s.size != 2) { toast("Выделите ровно два объекта, чтобы связать их"); return }
        val l = LinkEl().also { it.from = s[0].id; it.to = s[1].id; it.style = canvas.linkStyle; it.color = canvas.colorOf(Tool.LINK); it.width = canvas.widthOf(Tool.LINK) }
        canvas.doc.add(l); canvas.contentChanged()
        requestLinkLabel(l)
    }

    // ------------------------------------------------------------------ CanvasView.Host

    override fun onStateChanged() {
        if (!::bar.isInitialized) return
        if (canvas.tool != lastTool) { lastTool = canvas.tool; ownerOf(canvas.tool)?.let { subject = it } }
        val p = canvas.selection.singleOrNull() as? PlotEl
        if (p != null && p.kind == PlotEl.FX && p.id != lastPlotSel && !uiHidden) graph.open(p)
        lastPlotSel = p?.id ?: 0L
        graph.refresh()
        refreshUi()
    }

    override fun requestText(x: Float, y: Float, existing: TextEl?) {
        if (existing != null) { Dialogs.text(this, x, y, existing); return }
        fun draft(s: String, mode: Int, bg: Int = 0) = Dialogs.text(this, x, y, TextEl().also { it.id = -1L; it.text = s; it.mode = mode; it.bg = bg; it.size = 26f })
        when (canvas.textMode) {
            1 -> draft("", 0)
            2 -> draft("Дано:\n\nНайти:\n\nРешение:\n", 0)
            3 -> {
                val s = canvas.nextPointName()
                val b = MathText.layout(s, 24f)
                canvas.doc.add(TextEl().also { it.text = s; it.mode = 1; it.size = 24f; it.color = canvas.colorOf(Tool.TEXT); it.x = x - b.w / 2; it.y = y - (b.asc + b.desc) / 2 })
                canvas.contentChanged()
            }
            4 -> draft("", 0, 0xFFFEF3C7.toInt())
            else -> Dialogs.text(this, x, y, null)
        }
    }

    override fun requestEdit(e: El) {
        when (e) {
            is TextEl -> Dialogs.text(this, e.x, e.y, e)
            is PlotEl -> if (e.kind == PlotEl.FX) graph.open(e, true) else Dialogs.plot(this, e.kind, e)
            is AxesEl -> Dialogs.axes(this, e)
            is TableEl -> Dialogs.table(this, e)
            is PointEl -> Dialogs.rename(this, "Имя точки", e.name) { n -> canvas.doc.modify(listOf(e)) { e.name = n }; canvas.contentChanged() }
            is LineEl -> Dialogs.rename(this, "Подпись (формула)", e.label) { n -> canvas.doc.modify(listOf(e)) { e.label = n }; canvas.contentChanged() }
            is CircleEl -> Dialogs.rename(this, "Подпись окружности", e.label) { n -> canvas.doc.modify(listOf(e)) { e.label = n }; canvas.contentChanged() }
            is PolyEl -> Dialogs.rename(this, "Имена вершин через запятую", e.names) { n -> canvas.doc.modify(listOf(e)) { e.names = n }; canvas.contentChanged() }
            is AngleEl -> Dialogs.rename(this, "Обозначение угла", e.label) { n -> canvas.doc.modify(listOf(e)) { e.label = n }; canvas.contentChanged() }
            is StampEl -> if (e.kind in Stamps.MASSES)
                Dialogs.rename(this, "Обозначение массы (m_1, M, 2m…)", e.inner) { n -> canvas.doc.modify(listOf(e)) { e.inner = n }; canvas.contentChanged() }
            else Dialogs.rename(this, "Подпись", e.label) { n -> canvas.doc.modify(listOf(e)) { e.label = n }; canvas.contentChanged() }
            is StringEl -> Dialogs.rename(this, "Сила натяжения (пусто — без стрелок)", e.tension) { n -> canvas.doc.modify(listOf(e)) { e.tension = n }; canvas.contentChanged() }
            is LinkEl -> requestLinkLabel(e)
            else -> toast("Для этого объекта доступны цвет, толщина и трансформации")
        }
    }

    override fun requestLinkLabel(link: LinkEl) {
        Dialogs.linkLabel(this, link)
    }

    override fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onStylusDetected() {
        if (prefs.inputMode == 0) toast("Обнаружен стилус: теперь рисует только перо, пальцы двигают и масштабируют лист")
        refreshUi()
    }

    override fun onUiAction(action: Int) {
        when (action) {
            Prefs.A_QUICK_PNG -> Dialogs.quickPng(this)
            Prefs.A_TOGGLE_UI -> toggleUi()
            Prefs.A_TEXT -> selectTool(Tool.TEXT)
        }
    }

    // ------------------------------------------------------------------ Bluetooth / внешние перья

    private fun isPenName(n: String): Boolean {
        val s = n.lowercase()
        return listOf("pen", "stylus", "pencil", "перо", "стилус", "ручка", "s pen", "spen").any { s.contains(it) }
    }

    fun detectPens(announce: Boolean = false) {
        var active: String? = null
        var passive: String? = null
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            val external = if (Build.VERSION.SDK_INT >= 29) d.isExternal else true
            val stylus = d.supportsSource(InputDevice.SOURCE_STYLUS) || (Build.VERSION.SDK_INT >= 23 && d.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS))
            if (stylus && (external || isPenName(d.name))) active = d.name
            else if (external && isPenName(d.name)) passive = d.name
        }
        val newlyActive = active != null && activePen == null
        val newlyPassive = passive != null && passivePen == null
        activePen = active
        passivePen = passive
        if (active != null && prefs.inputMode == 0 && !prefs.stylusSeen) prefs.stylusSeen = true
        canvas.passivePenConnected = passive != null && active == null
        if (announce) {
            if (newlyActive) toast("Подключено перо «$active»: рука не рисует, рисует только перо")
            else if (newlyPassive) toast("Подключена Bluetooth-ручка «$passive»: включено распознавание пера по размеру касания")
        }
        refreshUi()
    }

    // ------------------------------------------------------------------ клавиатура и кнопки BT-пера

    private fun isPenKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (prefs.penKey != 0 && k == prefs.penKey) return true
        if (k in 308..311) return true // KEYCODE_STYLUS_BUTTON_PRIMARY/SECONDARY/TERTIARY/TAIL
        val dev = e.device
        if (dev != null && isPenName(dev.name) && k != KeyEvent.KEYCODE_BACK) return true
        return false
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (learningKey && e.action == KeyEvent.ACTION_DOWN && e.keyCode != KeyEvent.KEYCODE_BACK) {
            prefs.penKey = e.keyCode
            learningKey = false
            toast("Кнопка пера назначена: ${KeyEvent.keyCodeToString(e.keyCode)}")
            Dialogs.onKeyLearned(this)
            return true
        }
        if (isPenKey(e)) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) canvas.buttons.press()
            else if (e.action == KeyEvent.ACTION_UP) canvas.buttons.release()
            return true
        }
        if (e.action == KeyEvent.ACTION_DOWN && currentFocus !is android.widget.EditText) {
            val ctrl = e.isCtrlPressed
            when {
                ctrl && e.keyCode == KeyEvent.KEYCODE_Z && e.isShiftPressed -> { redo(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_Z -> { undo(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_Y -> { redo(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_S -> { saveNow(true); toast("Сохранено"); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_D -> { canvas.duplicateSelection(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_C -> { canvas.copySelection(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_X -> { canvas.copySelection(true); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_V -> { canvas.paste(); return true }
                ctrl && e.keyCode == KeyEvent.KEYCODE_A -> { canvas.selectAll(); return true }
                e.keyCode == KeyEvent.KEYCODE_FORWARD_DEL || e.keyCode == KeyEvent.KEYCODE_DEL -> { canvas.deleteSelection(); return true }
                e.keyCode == KeyEvent.KEYCODE_ESCAPE -> { canvas.clearSelection(); return true }
                !ctrl -> {
                    val t = when (e.keyCode) {
                        KeyEvent.KEYCODE_P -> Tool.PEN; KeyEvent.KEYCODE_B -> Tool.PENCIL; KeyEvent.KEYCODE_M -> Tool.MARKER
                        KeyEvent.KEYCODE_E -> Tool.ERASER; KeyEvent.KEYCODE_S -> Tool.SELECT; KeyEvent.KEYCODE_L -> Tool.LINE
                        KeyEvent.KEYCODE_C -> Tool.CIRCLE; KeyEvent.KEYCODE_R -> Tool.SHAPE; KeyEvent.KEYCODE_T -> Tool.TEXT
                        KeyEvent.KEYCODE_H -> Tool.HAND; KeyEvent.KEYCODE_A -> Tool.AXES; KeyEvent.KEYCODE_X -> Tool.POINT
                        else -> null
                    }
                    if (t != null) { selectTool(t); return true }
                    when (e.keyCode) {
                        KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> { canvas.zoomAround(1.25f, canvas.width / 2f, canvas.height / 2f); return true }
                        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> { canvas.zoomAround(0.8f, canvas.width / 2f, canvas.height / 2f); return true }
                        KeyEvent.KEYCODE_0 -> { canvas.fitAll(); return true }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    // ------------------------------------------------------------------ документы

    fun newDoc(saveCurrent: Boolean = true) {
        if (saveCurrent) saveNow(true) else handler.removeCallbacks(saveRun)
        val d = Doc()
        d.name = "Запись " + java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("ru")).format(java.util.Date())
        store.save(d, null)
        openDoc(d)
    }

    fun openDocById(id: String) {
        saveNow(true)
        val d = store.load(id)
        if (d == null) { toast("Не удалось открыть"); return }
        openDoc(d)
    }

    fun renameDoc() {
        Dialogs.rename(this, "Название", canvas.doc.name) { n -> if (n.isNotBlank()) renameNote(canvas.doc.id, n) }
    }

    /** Название общее для всех страниц записи. */
    fun renameNote(id: String, name: String) {
        if (store.base(id) == store.base(canvas.doc.id)) { canvas.doc.name = name; titleView.text = name; store.save(canvas.doc, null) }
        store.rename(id, name)
    }

    fun showDocs() {
        saveNow(true)
        Dialogs.documents(this)
    }

    // ------------------------------------------------------------------ файлы: экспорт/импорт

    class PendingExport(val format: String, val onlySel: Boolean, val withPaper: Boolean, val transparent: Boolean, val scale: Float)

    var pending: PendingExport? = null

    fun exportToFile(p: PendingExport) {
        pending = p
        val mime = when (p.format) { "png" -> "image/png"; "svg" -> "image/svg+xml"; "pdf" -> "application/pdf"; else -> "application/json" }
        val name = safeName(canvas.doc.name) + "." + (if (p.format == "json") "ppm.json" else p.format)
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = mime; putExtra(Intent.EXTRA_TITLE, name)
        }
        try { startActivityForResult(i, REQ_EXPORT) } catch (e: Exception) { toast("Нет приложения для сохранения файлов") }
    }

    private fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "canvas" }

    private fun writeExport(p: PendingExport, out: java.io.OutputStream) {
        val only = if (p.onlySel && canvas.selection.isNotEmpty()) canvas.selection.toList() else null
        when (p.format) {
            "png" -> {
                val bmp = Exporter.png(canvas.doc, only, p.scale, p.withPaper, p.transparent)
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                bmp.recycle()
            }
            "svg" -> out.write(Exporter.svg(canvas.doc, only, p.withPaper, p.transparent).toByteArray(Charsets.UTF_8))
            "pdf" -> Exporter.pdf(canvas.doc, only, p.withPaper, out)
            "json" -> {
                val o = canvas.doc.toJson()
                val rest = org.json.JSONArray()
                for (id in store.pages(canvas.doc.id)) if (id != canvas.doc.id) store.load(id)?.let { rest.put(it.toJson()) }
                if (rest.length() > 0) o.put("pages", rest)
                out.write(o.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }

    fun share(p: PendingExport) {
        try {
            val dir = File(cacheDir, "share").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val ext = if (p.format == "json") "ppm.json" else p.format
            val f = File(dir, safeName(canvas.doc.name).replace(' ', '_') + "." + ext)
            f.outputStream().use { writeExport(p, it) }
            val uri = ShareProvider.uriFor(f.name)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = when (p.format) { "png" -> "image/png"; "svg" -> "image/svg+xml"; "pdf" -> "application/pdf"; else -> "application/json" }
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "Поделиться"))
        } catch (e: Exception) {
            toast("Ошибка: ${e.message}")
        }
    }

    fun pickImage() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
        try { startActivityForResult(i, REQ_IMAGE) } catch (e: Exception) { toast("Нет приложения для выбора изображений") }
    }

    fun importProject() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        try { startActivityForResult(i, REQ_IMPORT) } catch (e: Exception) { toast("Нет приложения для выбора файлов") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_EXPORT -> {
                val p = pending ?: return
                try {
                    contentResolver.openOutputStream(uri)?.use { writeExport(p, it) }
                    toast("Сохранено: ${p.format.uppercase()}")
                } catch (e: Exception) { toast("Ошибка сохранения: ${e.message}") }
            }
            REQ_IMAGE -> insertImage(uri)
            REQ_IMPORT -> {
                try {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return
                    val o = JSONObject(text)
                    val d = Doc.fromJson(o)
                    d.id = "doc_" + System.currentTimeMillis()
                    saveNow(true)
                    store.save(d, null)
                    val rest = o.optJSONArray("pages")
                    if (rest != null) for (i in 0 until rest.length()) store.save(Doc.fromJson(rest.getJSONObject(i)).also { it.id = "${d.id}~${i + 2}"; it.name = d.name }, null)
                    openDoc(d)
                    toast("Запись открыта")
                } catch (e: Exception) { toast("Это не файл записи PaintPhyMath") }
            }
        }
    }

    private fun insertImage(uri: Uri) {
        try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (max(opts.outWidth, opts.outHeight) / sample > 1800) sample *= 2
            val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return
            val bos = ByteArrayOutputStream()
            val hasAlpha = bmp.hasAlpha()
            bmp.compress(if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 88, bos)
            val img = ImageEl()
            img.data = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            val c = canvas.centerWorld()
            val maxW = canvas.width * 0.6f / canvas.scale
            val k = min(1f, maxW / bmp.width)
            img.w = bmp.width * k; img.h = bmp.height * k
            img.x = c.x - img.w / 2; img.y = c.y - img.h / 2
            canvas.addAtCenter(img, true)
            canvas.tool = Tool.SELECT
            canvas.select(listOf(img))
        } catch (e: Exception) { toast("Не удалось вставить изображение") }
    }

    companion object {
        const val REQ_EXPORT = 11
        const val REQ_IMAGE = 12
        const val REQ_IMPORT = 13

        val PEN_COLORS = listOf(0xFF1D1B3A.toInt(), 0xFF2E2A8C.toInt(), 0xFFC2410C.toInt(), 0xFF15803D.toInt(), 0xFF0369A1.toInt(), 0xFFA16207.toInt())
        val DARK_COLORS = listOf(0xFFFFFFFF.toInt(), 0xFF93C5FD.toInt(), 0xFFFCA5A5.toInt(), 0xFF86EFAC.toInt(), 0xFF67E8F9.toInt(), 0xFFFDE047.toInt())
        val MARKER_COLORS = listOf(0xFFFFEB9C.toInt(), 0xFFC6EFD1.toInt(), 0xFFFFD2BD.toInt(), 0xFFC9D4FF.toInt(), 0xFFC3E8FB.toInt(), 0xFFD9DBE6.toInt())
    }
}
