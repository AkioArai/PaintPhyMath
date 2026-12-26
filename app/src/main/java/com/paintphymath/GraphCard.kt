package com.paintphymath

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Карточка справа: формула графика, нули, касательная и площадь — всё меняется на листе сразу. */
class GraphCard(private val a: MainActivity) : LinearLayout(a) {
    private var plotId = 0L
    private var tx: Doc.Tx? = null
    private var filling = false
    private val h = Handler(Looper.getMainLooper())
    private val commitRun = Runnable { commit() }
    private fun d(v: Float) = Ui.dpi(a, v)

    private val expr = field("0,5x^2 - 2").apply { imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI; setSingleLine() }
    private val zero = Popovers.check(a, "Нули", false) { on -> edit { it.zeros = on } }
    private val zeroV = value()
    private val tan = Popovers.check(a, "Касательная", false) { on -> edit { it.tangentAt = if (on) defaultX(it) else Float.NaN } }
    private val tanV = value()
    private val slider = SeekBar(a).apply { max = 400 }
    private val area = Popovers.check(a, "Площадь", false) { on -> edit { if (on) defaultArea(it) else { it.shadeA = Float.NaN; it.shadeB = Float.NaN } } }
    private val areaV = value()
    private val from = field("от"); private val to = field("до")
    private val range = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }

    init {
        orientation = VERTICAL
        background = Ui.round(Color.WHITE, Ui.dp(a, 14f), d(1f), Ui.SEP)
        elevation = Ui.dp(a, 6f)
        setPadding(d(10f), d(8f), d(10f), d(8f))
        visibility = View.GONE
        isClickable = true
        val top = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(Ui.text(a, "y =", 16f, Ui.TEXT).apply { setPadding(d(2f), 0, d(6f), 0) })
        top.addView(expr, LayoutParams(0, d(40f), 1f))
        top.addView(Ui.iconButton(a, "close", Ui.MUTED, 34f) { hide() }.withHint("Закрыть"))
        addView(top)
        fun row(c: CheckBox, v: TextView) = addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(c, LayoutParams(Ui.WRAP, d(38f)))
            addView(v, LayoutParams(0, Ui.WRAP, 1f))
        })
        row(zero, zeroV); row(tan, tanV)
        addView(slider, LayoutParams(Ui.MATCH, d(32f)))
        row(area, areaV)
        range.addView(Ui.text(a, "от", 13f, Ui.MUTED)); range.addView(from, LayoutParams(0, d(36f), 1f).apply { setMargins(d(6f), 0, d(8f), 0) })
        range.addView(Ui.text(a, "до", 13f, Ui.MUTED)); range.addView(to, LayoutParams(0, d(36f), 1f).apply { setMargins(d(6f), 0, 0, 0) })
        addView(range)
        val bottom = LinearLayout(a).apply { gravity = Gravity.END }
        bottom.addView(Ui.chip(a, "Ещё…", false) { plot()?.let { commit(); Dialogs.plot(a, it.kind, it) } })
        bottom.addView(Ui.chip(a, "Удалить", false) { plot()?.let { p -> commit(); a.canvas.doc.remove(listOf(p)); a.canvas.contentChanged() }; hide() })
        addView(bottom, LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = d(4f) })

        Ui.onText(expr) { s ->
            if (filling) return@onText
            val ok = Expr.tryParse(s) != null
            expr.setTextColor(if (ok || s.isBlank()) Ui.TEXT else Ui.FORCE)
            if (ok) edit { it.e1 = s.trim(); it.invalidateCache() }
        }
        expr.setOnEditorActionListener { _, _, _ -> a.dropFocus(); true }
        for (f in listOf(from, to)) Ui.onText(f) {
            if (filling) return@onText
            val x = num(from); val y = num(to)
            if (x != null && y != null) edit { it.shadeA = x; it.shadeB = y }
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                edit { val ax = axes(it) ?: return@edit; it.tangentAt = ((ax.xMin + (ax.xMax - ax.xMin) * p / 400f) * 20).roundToInt() / 20f }
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) { commit() }
        })
    }

    private fun value() = Ui.text(a, "", 13f, Ui.MUTED).apply { gravity = Gravity.END; maxLines = 2 }
    private fun field(hint: String) = Ui.input(a, hint, "").apply {
        setPadding(d(8f), 0, d(8f), 0)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun num(e: EditText) = Expr.tryParse(e.text.toString().trim())?.eval(Expr.baseVars())?.toFloat()?.takeIf { !it.isNaN() && !it.isInfinite() }
    private fun plot() = a.canvas.doc.find(plotId) as? PlotEl
    private fun axes(p: PlotEl) = a.canvas.doc.find(p.axesId) as? AxesEl
    private fun defaultX(p: PlotEl): Float { val ax = axes(p) ?: return 1f; return if (1f in ax.xMin..ax.xMax) 1f else (ax.xMin + ax.xMax) / 2 }
    private fun defaultArea(p: PlotEl) {
        val ax = axes(p) ?: return
        val r = p.roots(ax.xMin.toDouble(), ax.xMax.toDouble())
        if (r.size >= 2) { p.shadeA = r[0].toFloat(); p.shadeB = r[1].toFloat() } else { p.shadeA = max(0f, ax.xMin); p.shadeB = min(2f, ax.xMax) }
    }

    /** Правки объединяются: одна серия изменений — один шаг отмены. */
    private fun edit(f: (PlotEl) -> Unit) {
        if (filling) return
        val p = plot() ?: return
        val t = tx ?: a.canvas.doc.begin().also { tx = it }
        t.touch(p)
        f(p)
        a.canvas.contentChanged()
        sync(false)
        h.removeCallbacks(commitRun); h.postDelayed(commitRun, 800)
    }

    fun commit() {
        h.removeCallbacks(commitRun)
        val t = tx ?: return
        tx = null
        t.commit()
        a.onStateChanged()
    }

    fun open(p: PlotEl, focus: Boolean = false) {
        if (p.id != plotId) commit()
        plotId = p.id
        visibility = View.VISIBLE
        sync(true)
        if (focus) { expr.requestFocus(); expr.selectAll(); a.showKeyboard(expr) }
    }

    fun hide() {
        if (visibility == View.GONE) return
        commit(); plotId = 0L
        visibility = View.GONE
        a.dropFocus()
    }

    fun enableTangent() { if (!tan.isChecked) tan.isChecked = true }
    fun enableArea() { if (!area.isChecked) area.isChecked = true }

    val isOpen get() = visibility == View.VISIBLE

    /** После отмены или удаления объекты пересоздаются — карточка подхватывает новое состояние. */
    fun refresh(force: Boolean = false) {
        if (!isOpen || tx != null) return
        if (plot() == null) hide() else sync(force || !expr.hasFocus() && !from.hasFocus() && !to.hasFocus())
    }

    private fun n(v: Float) = Expr.fmt(v.toDouble(), 3).replace("−", "-")

    private fun sync(texts: Boolean) {
        val p = plot() ?: return
        val ax = axes(p) ?: return
        filling = true
        if (texts && expr.text.toString() != p.e1) expr.setText(p.e1)
        zero.isChecked = p.zeros
        val hasT = !p.tangentAt.isNaN(); tan.isChecked = hasT
        val hasA = !p.shadeA.isNaN() && !p.shadeB.isNaN(); area.isChecked = hasA
        if (hasA && !from.hasFocus() && !to.hasFocus()) { if (from.text.toString() != n(p.shadeA)) from.setText(n(p.shadeA)); if (to.text.toString() != n(p.shadeB)) to.setText(n(p.shadeB)) }
        slider.visibility = if (hasT) View.VISIBLE else View.GONE
        range.visibility = if (hasA) View.VISIBLE else View.GONE
        if (hasT && !slider.isPressed) slider.progress = ((p.tangentAt - ax.xMin) / (ax.xMax - ax.xMin) * 400).roundToInt()
        zeroV.text = if (!p.zeros) "" else p.roots(ax.xMin.toDouble(), ax.xMax.toDouble()).let { r -> if (r.isEmpty()) "нет" else r.take(4).joinToString("; ") { Expr.fmt(it, 2) } + if (r.size > 4) "…" else "" }
        tanV.text = if (!hasT) "" else "x₀ = ${Expr.fmt(p.tangentAt.toDouble(), 2)}\nk = ${Expr.fmt(p.slopeAt(p.tangentAt.toDouble()), 3)}"
        areaV.text = if (!hasA) "" else Expr.fmt(p.integral(p.shadeA.toDouble(), p.shadeB.toDouble()), 4)
        filling = false
    }
}
