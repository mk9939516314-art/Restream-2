package com.restream.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*

/** Shared premium UI pieces: bottom sheets and settings rows. */
object Ui {
    val SHEET = Color.parseColor("#101114")
    val ROW = Color.parseColor("#2B2B2F")
    val MUTED = Color.parseColor("#9A9AA3")
    val ACC = Color.parseColor("#FF5A36")

    fun dp(c: Context, n: Int) = (n * c.resources.displayMetrics.density).toInt()
    fun round(c: Context, color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(c, r).toFloat(); if (stroke != 0) setStroke(dp(c, 1), stroke) }

    /** Bottom sheet with a grabber, a title and a close button. */
    fun sheet(a: Activity, title: String, content: View): Dialog {
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(SHEET); val r = dp(a, 26).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            setPadding(dp(a, 22), dp(a, 10), dp(a, 22), dp(a, 24))
        }
        box.addView(View(a).apply { background = round(a, Color.parseColor("#3A3A3F"), 3) },
            LinearLayout.LayoutParams(dp(a, 40), dp(a, 5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(a, 12) })
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(a).apply { text = title; setTextColor(Color.WHITE); textSize = 21f; setTypeface(typeface, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(ImageView(a).apply { setImageResource(R.drawable.ic_close); setColorFilter(Color.WHITE); setPadding(dp(a, 8), dp(a, 8), dp(a, 8), dp(a, 8)); setOnClickListener { d.dismiss() } },
            LinearLayout.LayoutParams(dp(a, 40), dp(a, 40)))
        box.addView(head)
        box.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(a, 10) })
        d.setContentView(ScrollView(a).apply { addView(box); isVerticalScrollBarEnabled = false })
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f); attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
        }
        return d
    }

    /** Settings row: round icon, small label, large value, chevron. */
    fun row(a: Activity, icon: Int, label: String, value: String, onClick: () -> Unit): View = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(a, 12), 0, dp(a, 12)); setOnClickListener { onClick() }
        addView(ImageView(a).apply { setImageResource(icon); setColorFilter(Color.WHITE); setPadding(dp(a, 16), dp(a, 16), dp(a, 16), dp(a, 16))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ROW) } }, LinearLayout.LayoutParams(dp(a, 64), dp(a, 64)))
        addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL
            addView(TextView(a).apply { text = label; setTextColor(MUTED); textSize = 14f })
            addView(TextView(a).apply { text = value; setTextColor(Color.WHITE); textSize = 20f }) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(a, 16) })
        addView(ImageView(a).apply { setImageResource(R.drawable.ic_chevron); setColorFilter(MUTED) }, LinearLayout.LayoutParams(dp(a, 24), dp(a, 24)))
    }

    /** Simple choose-one sheet. */
    fun choose(a: Activity, title: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: Dialog
        items.forEachIndexed { i, t ->
            list.addView(TextView(a).apply {
                text = t; textSize = 18f; setTextColor(if (i == selected) ACC else Color.WHITE)
                if (i == selected) setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(a, 6), dp(a, 15), dp(a, 6), dp(a, 15))
                setOnClickListener { onPick(i); d.dismiss() }
            })
        }
        d = sheet(a, title, list); d.show()
    }
}
