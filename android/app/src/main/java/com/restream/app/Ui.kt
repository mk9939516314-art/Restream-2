package com.restream.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.*

/** Design system: colours, cards, buttons, rows and bottom sheets. */
object Ui {
    val BG = Color.parseColor("#141924")
    val CARD = Color.parseColor("#1C2331")
    val LINE = Color.parseColor("#2C3547")
    val SHEET = Color.parseColor("#10141D")
    val ROW = Color.parseColor("#252D3D")
    val MUTED = Color.parseColor("#8F9BB0")
    val ACC = Color.parseColor("#7C6CF2")
    val DANGER = Color.parseColor("#E5484D")
    val GOOD = Color.parseColor("#3DD68C")

    fun dp(c: Context, n: Int) = (n * c.resources.displayMetrics.density).toInt()
    fun round(c: Context, color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(c, r).toFloat(); if (stroke != 0) setStroke(dp(c, 1), stroke) }
    fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
    fun ripple(bg: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(Color.argb(50, 255, 255, 255)), bg, null)
    fun lp(c: Context, top: Int = 0, w: Int = -1, h: Int = -2) = LinearLayout.LayoutParams(w, h).apply { topMargin = dp(c, top) }

    fun text(c: Context, t: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(c).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD) }

    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    fun line(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun card(c: Context) = column(c).apply { background = round(c, CARD, 18, LINE); val p = dp(c, 16); setPadding(p, p, p, p) }

    fun button(c: Context, t: String, color: Int = ACC, onClick: () -> Unit) = TextView(c).apply {
        text = t; textSize = 16f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
        setPadding(dp(c, 18), dp(c, 15), dp(c, 18), dp(c, 15)); background = ripple(round(c, color, 16))
        isClickable = true; setOnClickListener { onClick() }
    }

    fun icon(c: Context, res: Int, size: Int, pad: Int, bg: Int? = null, tint: Int = Color.WHITE, onClick: (() -> Unit)? = null) = ImageView(c).apply {
        setImageResource(res); setColorFilter(tint); val p = dp(c, pad); setPadding(p, p, p, p)
        if (bg != null) background = ripple(oval(bg))
        layoutParams = LinearLayout.LayoutParams(dp(c, size), dp(c, size))
        if (onClick != null) setOnClickListener { onClick() }
    }

    /** Dark full-screen page that keeps clear of status and navigation bars. */
    fun page(a: Activity, content: View) {
        a.window.statusBarColor = BG; a.window.navigationBarColor = BG
        content.setBackgroundColor(BG)
        content.setOnApplyWindowInsetsListener { v, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else @Suppress("DEPRECATION") v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }
        a.setContentView(content)
    }

    fun field(c: Context, hint: String) = EditText(c).apply {
        this.hint = hint; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(MUTED); textSize = 16f
        background = round(c, ROW, 14); setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
    }

    /** Bottom sheet with a grabber, a title and a close button. */
    fun sheet(a: Activity, title: String, content: View): Dialog {
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = column(a).apply {
            background = GradientDrawable().apply { setColor(SHEET); val r = dp(a, 26).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            setPadding(dp(a, 22), dp(a, 10), dp(a, 22), dp(a, 24))
        }
        box.addView(View(a).apply { background = round(a, LINE, 3) },
            LinearLayout.LayoutParams(dp(a, 40), dp(a, 5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(a, 12) })
        val head = line(a)
        head.addView(text(a, title, 20f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(icon(a, R.drawable.ic_close, 40, 9) { d.dismiss() })
        box.addView(head)
        box.addView(content, lp(a, 10))
        d.setContentView(ScrollView(a).apply { addView(box); isVerticalScrollBarEnabled = false })
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.6f); attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
        }
        return d
    }

    /** Settings row: round icon, small label, large value, chevron. */
    fun row(a: Activity, icon: Int, label: String, value: String, onClick: () -> Unit): View = line(a).apply {
        setPadding(dp(a, 14), dp(a, 12), dp(a, 14), dp(a, 12)); background = ripple(round(a, CARD, 16, LINE)); setOnClickListener { onClick() }
        addView(icon(a, icon, 42, 10, ROW))
        addView(column(a).apply {
            addView(text(a, label, 13f, MUTED))
            addView(text(a, value, 16f, bold = true))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(a, 14) })
        addView(icon(a, R.drawable.ic_chevron, 22, 0, tint = MUTED))
    }

    /** Simple choose-one sheet. */
    fun choose(a: Activity, title: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val list = column(a)
        lateinit var d: Dialog
        items.forEachIndexed { i, t ->
            list.addView(text(a, t, 17f, if (i == selected) ACC else Color.WHITE, i == selected).apply {
                setPadding(dp(a, 6), dp(a, 15), dp(a, 6), dp(a, 15))
                setOnClickListener { d.dismiss(); onPick(i) }
            })
        }
        d = sheet(a, title, list); d.show()
    }
}
