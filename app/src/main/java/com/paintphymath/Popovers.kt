package com.paintphymath

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView

/** Маленькие окошки у кнопок: бумага, перо, сохранение, наборы предметов. */
object Popovers {
    private fun dpi(c: Context, v: Float) = Ui.dpi(c, v)

    /** Карточка с прокруткой не выше экрана, привязанная к кнопке. */
    fun show(a: MainActivity, anchor: View, widthDp: Float, body: LinearLayout): PopupWindow {
        val w = dpi(a, widthDp)
        body.setPadding(dpi(a, 8f), dpi(a, 8f), dpi(a, 8f), dpi(a, 8f))
        val sc = ScrollView(a).apply { addView(body); isVerticalScrollBarEnabled = false }
        val loc = IntArray(2).also { anchor.getLocationInWindow(it) }
        val rootH = a.window.decorView.height
        sc.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val below = rootH - loc[1] - anchor.height - dpi(a, 16f)
        val above = loc[1] - dpi(a, 16f)
        val up = below < sc.measuredHeight && above > below
        val h = minOf(sc.measuredHeight, maxOf(if (up) above else below, dpi(a, 160f)))
        val pw = PopupWindow(sc, w, h, true)
        pw.setBackgroundDrawable(Ui.round(Color.WHITE, Ui.dp(a, 14f), dpi(a, 1f), Ui.SEP))
        pw.elevation = Ui.dp(a, 10f)
        pw.isOutsideTouchable = true
        val x = (loc[0] + anchor.width / 2 - w / 2).coerceIn(dpi(a, 8f), maxOf(dpi(a, 8f), a.window.decorView.width - w - dpi(a, 8f)))
        val y = if (up) loc[1] - h - dpi(a, 6f) else loc[1] + anchor.height + dpi(a, 6f)
        pw.showAtLocation(a.window.decorView, Gravity.NO_GRAVITY, x, y)
        return pw
    }

    fun column(a: Context) = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    fun title(a: Context, s: String) = Ui.text(a, s, 13f, Ui.MUTED).apply { setPadding(dpi(a, 8f), dpi(a, 8f), dpi(a, 8f), dpi(a, 4f)) }

    fun item(a: Context, label: String, on: Boolean = false, value: String = "", act: () -> Unit) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dpi(a, 8f), 0, dpi(a, 8f), 0)
        background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dp(a, 8f)) else null, Ui.dp(a, 8f))
        addView(Ui.text(a, label, 14f, if (on) Ui.ACCENT else Ui.TEXT).apply { maxLines = 1 }, LinearLayout.LayoutParams(if (value.isEmpty()) 0 else Ui.WRAP, Ui.WRAP, if (value.isEmpty()) 1f else 0f))
        if (value.isNotEmpty()) addView(Ui.text(a, value, 14f, Ui.ACCENT).apply { gravity = Gravity.END; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dpi(a, 10f), 0, 0, 0) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        layoutParams = LinearLayout.LayoutParams(Ui.MATCH, dpi(a, 40f))
        isClickable = true
        setOnClickListener { act() }
    }

    fun check(a: Context, label: String, value: Boolean, set: (Boolean) -> Unit) = CheckBox(a).apply {
        text = label; isChecked = value
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f); setTextColor(Ui.TEXT)
        buttonTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        layoutParams = LinearLayout.LayoutParams(Ui.MATCH, dpi(a, 40f))
        setOnCheckedChangeListener { _, b -> set(b) }
    }

    fun line(a: Context) = View(a).apply {
        setBackgroundColor(Ui.SEP)
        layoutParams = LinearLayout.LayoutParams(Ui.MATCH, dpi(a, 1f)).apply { setMargins(dpi(a, 8f), dpi(a, 6f), dpi(a, 8f), dpi(a, 6f)) }
    }

    // ------------------------------------------------------------------ бумага

    fun paper(a: MainActivity, anchor: View) {
        val cv = a.canvas
        val col = column(a)
        var pw: PopupWindow? = null
        for ((i, n) in listOf(1 to "Клетка", 2 to "Точки", 3 to "Линейка", 4 to "Миллиметровка", 5 to "Полярная", 0 to "Чистая"))
            col.addView(item(a, n, cv.doc.paper == i) { cv.doc.paper = i; cv.doc.touch(); cv.invalidateCache(); pw?.dismiss() })
        col.addView(line(a))
        val row = Ui.wrapRow(a).apply { gravity = Gravity.CENTER }
        for ((c, n) in Paper.COLORS) {
            val sw = Ui.Swatch(a, c, c == cv.doc.paperColor).withHint(n)
            sw.setOnClickListener { a.setPaperColor(c); pw?.dismiss() }
            row.addView(sw, LinearLayout.LayoutParams(dpi(a, 32f), dpi(a, 40f)))
        }
        col.addView(row)
        pw = show(a, anchor, 184f, col)
    }

    // ------------------------------------------------------------------ перо и рука

    fun pen(a: MainActivity, anchor: View) {
        val p = a.prefs
        val col = column(a)
        var pw: PopupWindow? = null
        fun build() {
            col.removeAllViews()
            val head = Ui.wrapRow(a).apply { setPadding(dpi(a, 8f), dpi(a, 6f), dpi(a, 8f), dpi(a, 4f)) }
            head.addView(Ui.text(a, a.penName ?: "Перо", 14f, Ui.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            head.addView(Ui.text(a, if (a.penName != null) "подключено" else if (p.stylusSeen) "работает" else "не найдено", 13f, Ui.MUTED))
            col.addView(head)
            col.addView(check(a, "Рука не рисует", a.canvas.effectiveInputMode() != 3) { on ->
                p.inputMode = when { !on -> 3; a.canvas.passivePenConnected -> 2; else -> 1 }
                a.onStateChanged()
            })
            col.addView(check(a, "Рука не двигает лист", p.canvasLock) { p.canvasLock = it; a.onStateChanged() })
            col.addView(check(a, "Отмена касанием двух пальцев", p.gestureUndo) { p.gestureUndo = it })
            col.addView(check(a, "Толщина от нажима", p.pressure) { p.pressure = it })
            col.addView(line(a))
            col.addView(title(a, "Кнопка на пере"))
            fun act(label: String, cur: Int, set: (Int) -> Unit) = col.addView(item(a, label, value = Prefs.actionName(cur) + " ▾") {
                val names = Prefs.ACTIONS.map { it.second }.toTypedArray()
                AlertDialog.Builder(a).setTitle(label).setSingleChoiceItems(names, Prefs.ACTIONS.indexOfFirst { it.first == cur }) { d, i ->
                    set(Prefs.ACTIONS[i].first); d.dismiss(); build()
                }.show()
            })
            act("1 нажатие", p.btnSingle) { p.btnSingle = it }
            act("2 нажатия", p.btnDouble) { p.btnDouble = it }
            act("3 нажатия", p.btnTriple) { p.btnTriple = it }
            act("Удерживать", p.btnHold) { p.btnHold = it }
            col.addView(line(a))
            col.addView(item(a, "Рисует не то? Настроить перо…") { pw?.dismiss(); Dialogs.inputMode(a) })
            col.addView(item(a, "Все настройки…") { pw?.dismiss(); Dialogs.settings(a) })
        }
        build()
        pw = show(a, anchor, 316f, col)
    }

    // ------------------------------------------------------------------ сохранение

    private var saveOnlySel = false
    private var savePaper = true
    private var saveClear = false
    private var saveScale = 2f
    private var saveShare = false

    fun save(a: MainActivity, anchor: View, selection: Boolean = false) {
        val hasSel = a.canvas.selection.isNotEmpty()
        saveOnlySel = selection && hasSel
        val col = column(a)
        var pw: PopupWindow? = null
        fun go(f: String) {
            pw?.dismiss()
            val p = MainActivity.PendingExport(f, saveOnlySel, savePaper, saveClear, saveScale)
            if (saveShare) a.share(p) else a.exportToFile(p)
        }
        val where = Ui.wrapRow(a)
        fun bw() {
            where.removeAllViews()
            where.addView(Ui.chip(a, "В файл", !saveShare) { saveShare = false; bw() }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            where.addView(Ui.chip(a, "Отправить", saveShare) { saveShare = true; bw() }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }
        bw(); col.addView(where)
        val fmt = Ui.wrapRow(a)
        for (f in listOf("png", "svg", "pdf")) fmt.addView(Ui.button(a, f.uppercase(), true) { go(f) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(dpi(a, 3f), dpi(a, 6f), dpi(a, 3f), dpi(a, 6f)) })
        col.addView(fmt)
        if (hasSel) col.addView(check(a, "Только выделенное", saveOnlySel) { saveOnlySel = it })
        col.addView(check(a, "С разлиновкой", savePaper) { savePaper = it })
        col.addView(check(a, "Прозрачный фон", saveClear) { saveClear = it })
        val q = Ui.wrapRow(a)
        fun bq() {
            q.removeAllViews()
            q.addView(Ui.text(a, "PNG", 13f, Ui.MUTED).apply { setPadding(dpi(a, 8f), 0, dpi(a, 6f), 0) })
            for (s in listOf(1f, 2f, 3f, 4f)) q.addView(Ui.chip(a, "×${s.toInt()}", s == saveScale) { saveScale = s; bq() })
        }
        bq(); col.addView(q)
        col.addView(line(a))
        col.addView(item(a, "Файл записи (копия)…") { go("json") })
        pw = show(a, anchor, 250f, col)
    }

    // ------------------------------------------------------------------ наборы предметов

    fun stamps(a: MainActivity, anchor: View, cats: List<String>) {
        val col = column(a)
        var pw: PopupWindow? = null
        val n = if (cats.size > 1) 5 else 4
        for (cat in cats) {
            if (cats.size > 1) col.addView(title(a, cat))
            val grid = GridLayout(a).apply { columnCount = n }
            for (d in Stamps.ALL.filter { it.cat == cat }) {
                val tile = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    background = Ui.ripple(if (a.canvas.tool == Tool.STAMP && d.kind == a.canvas.stampKind) Ui.round(Ui.ACCENT_SOFT, Ui.dp(a, 10f)) else null, Ui.dp(a, 10f))
                    isClickable = true
                    setOnClickListener { pw?.dismiss(); a.pickStamp(d.kind) }
                }
                tile.addView(Dialogs.StampPreview(a, d.kind), LinearLayout.LayoutParams(dpi(a, 46f), dpi(a, 34f)))
                tile.addView(Ui.text(a, d.title, 12f, Ui.TEXT).apply { gravity = Gravity.CENTER; maxLines = 2 }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
                grid.addView(tile, GridLayout.LayoutParams().apply { width = dpi(a, 82f); height = dpi(a, 74f) })
            }
            col.addView(grid)
        }
        pw = show(a, anchor, n * 82f + 16f, col)
    }

    fun schemes(a: MainActivity, anchor: View) {
        val col = column(a)
        var pw: PopupWindow? = null
        Dialogs.SCHEMES.forEachIndexed { i, s -> col.addView(item(a, s) { pw?.dismiss(); a.canvas.insertScheme(i) }) }
        pw = show(a, anchor, 300f, col)
    }

    fun shapes(a: MainActivity, anchor: View) {
        val col = column(a)
        var pw: PopupWindow? = null
        val grid = GridLayout(a).apply { columnCount = 4 }
        for (m in listOf(0, 1, 9, 4, 2, 8, 3, 13, 5, 11, 10, 7, 12, CanvasView.SHAPE_POLY)) {
            val on = m == a.canvas.shapeMode
            val tile = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = Ui.ripple(if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dp(a, 10f)) else null, Ui.dp(a, 10f))
                isClickable = true
                setOnClickListener { pw?.dismiss(); a.canvas.shapeMode = m; a.selectTool(Tool.SHAPE); a.onStateChanged() }
            }
            tile.addView(Dialogs.ShapeIcon(a, m, on), LinearLayout.LayoutParams(dpi(a, 44f), dpi(a, 36f)))
            tile.addView(Ui.text(a, CanvasView.SHAPES[m], 12f, Ui.TEXT).apply { gravity = Gravity.CENTER; maxLines = 2 }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
            grid.addView(tile, GridLayout.LayoutParams().apply { width = dpi(a, 108f); height = dpi(a, 80f) })
        }
        col.addView(grid)
        pw = show(a, anchor, 448f, col)
    }

    /** Цвет, размер и толщина выделенного. */
    fun style(a: MainActivity, anchor: View) {
        val cv = a.canvas
        val col = column(a)
        val colors = Ui.wrapRow(a)
        fun bc() {
            colors.removeAllViews()
            val cur = cv.selection.firstOrNull()?.color ?: 0
            for (c in a.palette(Tool.PEN)) colors.addView(Ui.Swatch(a, c, c == cur).apply { setOnClickListener { cv.recolorSelection(c); bc() } }, LinearLayout.LayoutParams(dpi(a, 32f), dpi(a, 40f)))
            colors.addView(Ui.iconButton(a, "palette", Ui.MUTED, 36f) { Dialogs.colorPicker(a, cur) { c -> cv.recolorSelection(c); bc() } }.withHint("Другой цвет"))
        }
        bc(); col.addView(colors)
        fun step(label: String, minus: () -> Unit, plus: () -> Unit) {
            val r = Ui.wrapRow(a)
            r.addView(Ui.text(a, label, 14f, Ui.TEXT).apply { setPadding(dpi(a, 8f), 0, 0, 0) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            for ((s, f) in listOf("−" to minus, "+" to plus)) r.addView(Ui.chip(a, s, false) { f() }.also { b -> Ui.repeatOnHold(b, f) }, LinearLayout.LayoutParams(dpi(a, 44f), dpi(a, 36f)).apply { setMargins(dpi(a, 3f), dpi(a, 3f), dpi(a, 3f), dpi(a, 3f)) })
            col.addView(r)
        }
        step("Размер", { cv.scaleSelection(1 / 1.1f) }, { cv.scaleSelection(1.1f) })
        step("Толщина", { cv.rewidthSelection(1 / 1.2f) }, { cv.rewidthSelection(1.2f) })
        show(a, anchor, 252f, col)
    }

    fun menu(a: MainActivity, anchor: View, widthDp: Float, items: List<Pair<String, () -> Unit>>) {
        val col = column(a)
        var pw: PopupWindow? = null
        for ((s, f) in items) col.addView(item(a, s) { pw?.dismiss(); f() })
        pw = show(a, anchor, widthDp, col)
    }
}
