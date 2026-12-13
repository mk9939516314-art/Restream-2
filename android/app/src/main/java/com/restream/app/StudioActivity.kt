package com.restream.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.*
import java.util.IdentityHashMap

/** Studio: place, move, resize and layer every source on the stream canvas (screen capture included). */
class StudioActivity : Activity() {
    private lateinit var list: MutableList<Overlay>
    private lateinit var canvasView: StudioCanvas
    private val bmps = IdentityHashMap<Overlay, Bitmap?>()
    private var aspect = "9:16"
    private var capLandscape = true
    private var selected = -1              // -1 none, 0 screen, k+1 overlay k
    private val prefs by lazy { getSharedPreferences("rs", Context.MODE_PRIVATE) }
    private fun dp(n: Int) = Ui.dp(this, n)

    private fun aspectValue(): Float = when (aspect) { "16:9" -> 16f / 9f; "1:1" -> 1f; "4:5" -> 0.8f; else -> 9f / 16f }
    private fun sourceAspect(): Float {
        val dm = resources.displayMetrics
        val l = maxOf(dm.widthPixels, dm.heightPixels).toFloat(); val s = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        return if (capLandscape) l / s else s / l
    }
    private fun render(o: Overlay) { bmps[o] = OverlayRenderer.render(this, o) }

    inner class StudioCanvas(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var mode = 0           // 0 none, 1 move, 2 resize
        private var lx = 0f; private var ly = 0f; private var moved = false; private var downSel = -1
        override fun onMeasure(w: Int, h: Int) {
            val aw = MeasureSpec.getSize(w).toFloat(); val ah = MeasureSpec.getSize(h).toFloat()
            val r = aspectValue()
            val cw = minOf(aw, ah * r); setMeasuredDimension(cw.toInt(), (cw / r).toInt())
        }
        private fun screenRect(): RectF {
            val b = Scene.box(sourceAspect(), width.toFloat() / height)
            return RectF(b[0] * width, b[1] * height, (b[0] + b[2]) * width, (b[1] + b[3]) * height)
        }
        private fun rectOf(i: Int): RectF {
            if (i == 0) return screenRect()
            val o = list[i - 1]; val bm = bmps[o]
            val w = o.size / 100f * width
            val h = if (bm != null) w * bm.height / bm.width else w * 0.4f
            return RectF(o.x / 100f * width, o.y / 100f * height, o.x / 100f * width + w, o.y / 100f * height + h)
        }
        override fun onDraw(cv: Canvas) {
            p.style = Paint.Style.FILL; p.color = Color.parseColor("#080A10"); cv.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
            val sr = screenRect()
            p.color = Color.parseColor("#101A30"); cv.drawRect(sr, p)
            p.color = Color.WHITE; p.textSize = dp(13).toFloat(); p.textAlign = Paint.Align.CENTER
            val lab = if (capLandscape) "(Landscape)" else "(Portrait)"
            cv.drawText("Screen capture", sr.centerX(), sr.centerY() + dp(2), p)
            cv.drawText(lab, sr.centerX(), sr.centerY() + dp(20), p)
            for (i in list.indices) {
                val o = list[i]; if (!o.enabled) continue
                val bm = bmps[o] ?: continue
                cv.drawBitmap(bm, null, rectOf(i + 1), null)
            }
            if (selected >= 0 && (selected == 0 || list.getOrNull(selected - 1)?.enabled == true)) {
                val r = rectOf(selected)
                p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat(); p.color = Color.WHITE; cv.drawRect(r, p)
                p.style = Paint.Style.FILL
                cv.drawCircle(r.right, r.bottom, dp(15).toFloat(), p)
                p.color = Color.parseColor("#222222"); p.strokeWidth = dp(2).toFloat(); p.style = Paint.Style.STROKE
                cv.drawLine(r.right - dp(6), r.bottom + dp(6), r.right + dp(6), r.bottom - dp(6), p)
                if (selected == 0) {
                    p.style = Paint.Style.FILL; p.color = Color.WHITE; cv.drawCircle(r.left + dp(22), r.top + dp(22), dp(16).toFloat(), p)
                    val d = resources.getDrawable(if (Scene.locked) R.drawable.ic_lock else R.drawable.ic_unlock, null).mutate()
                    d.setTint(Color.BLACK); val cx = (r.left + dp(22)).toInt(); val cy = (r.top + dp(22)).toInt()
                    d.setBounds(cx - dp(9), cy - dp(9), cx + dp(9), cy + dp(9)); d.draw(cv)
                }
            }
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val x = e.x; val y = e.y
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    moved = false; lx = x; ly = y; downSel = selected
                    // lock button
                    if (selected == 0) { val r = rectOf(0); if (Math.hypot((x - r.left - dp(22)).toDouble(), (y - r.top - dp(22)).toDouble()) < dp(20)) {
                        Scene.locked = !Scene.locked; Scene.save(this@StudioActivity); invalidate(); mode = 0; return true } }
                    // resize handle of the selected box
                    if (selected >= 0) { val r = rectOf(selected); if (Math.hypot((x - r.right).toDouble(), (y - r.bottom).toDouble()) < dp(26)) { mode = 2; return true } }
                    var hit = -1
                    for (i in list.size downTo 0) { if (i > 0 && !list[i - 1].enabled) continue; if (rectOf(i).contains(x, y)) { hit = i; break } }
                    selected = hit; mode = if (hit >= 0) 1 else 0; invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = x - lx; val dy = y - ly
                    if (Math.abs(dx) + Math.abs(dy) > dp(2)) moved = true
                    if (mode == 1 && selected >= 0) {
                        if (selected == 0) { if (!Scene.locked) {
                            val r = rectOf(0); Scene.mode = "custom"
                            Scene.rw = r.width() / width; Scene.rh = r.height() / height
                            Scene.rx = (r.left + dx) / width; Scene.ry = (r.top + dy) / height } }
                        else { val o = list[selected - 1]; o.x = (o.x + dx / width * 100f).coerceIn(-20f, 100f); o.y = (o.y + dy / height * 100f).coerceIn(-20f, 100f) }
                        lx = x; ly = y; invalidate()
                    } else if (mode == 2 && selected >= 0) {
                        val r = rectOf(selected)
                        if (selected == 0) { if (!Scene.locked) {
                            val nw = (x - r.left).coerceAtLeast(width * 0.12f); Scene.mode = "custom"
                            Scene.rx = r.left / width; Scene.ry = r.top / height
                            Scene.rw = nw / width; Scene.rh = nw / sourceAspect() / height } }
                        else { val o = list[selected - 1]; o.size = ((x - r.left) / width * 100f).coerceIn(3f, 100f) }
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (mode != 0) { Scene.save(this@StudioActivity); OverlayStore.save(this@StudioActivity, list); pushLive() }
                    if (mode == 1 && !moved && selected > 0 && downSel == selected) editSheet(selected - 1)
                    mode = 0
                }
            }
            return true
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#1C1C1E"); window.navigationBarColor = Color.parseColor("#0B0B0D")
        list = OverlayStore.load(this); Scene.load(this)
        aspect = prefs.getString("aspect", "9:16") ?: "9:16"
        capLandscape = prefs.getBoolean("capLand", true)
        list.forEach { render(it) }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#1C1C1E")) }
        canvasView = StudioCanvas(this)
        root.addView(canvasView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { topMargin = dp(100); bottomMargin = dp(60) })
        val back = ImageView(this).apply { setImageResource(R.drawable.ic_back); setColorFilter(Color.WHITE); setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#2C2C2E")) }; setOnClickListener { finish() } }
        root.addView(back, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.TOP or Gravity.START).apply { topMargin = dp(40); marginStart = dp(18) })
        val bar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.round(this@StudioActivity, Color.parseColor("#333336"), 30); setPadding(dp(8), dp(10), dp(8), dp(10)) }
        fun tool(res: Int, f: () -> Unit) = ImageView(this).apply { setImageResource(res); setColorFilter(Color.WHITE); setPadding(dp(13), dp(13), dp(13), dp(13)); setOnClickListener { f() } }
        listOf(tool(R.drawable.ic_plus) { addSheet() }, tool(R.drawable.ic_layers) { layersSheet() },
            tool(R.drawable.ic_grid) { layoutSheet() }, tool(R.drawable.ic_rotate) { cycleAspect() })
            .forEach { bar.addView(it, LinearLayout.LayoutParams(dp(52), dp(52))) }
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(40); marginEnd = dp(14) })
        root.setOnApplyWindowInsetsListener { v, ins ->
            val t = if (android.os.Build.VERSION.SDK_INT >= 30) ins.getInsets(WindowInsets.Type.systemBars()).top else 0
            v.setPadding(0, t, 0, 0); ins }
        setContentView(root)
    }

    private fun pushLive() {
        val s = prefs.getString("status", "Offline") ?: "Offline"
        if (s != "Offline" && !s.startsWith("Error"))
            startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_OVERLAYS))
    }
    private fun persist() { OverlayStore.save(this, list); Scene.save(this); canvasView.requestLayout(); canvasView.invalidate(); pushLive() }
    override fun onPause() { super.onPause(); persist() }

    private fun cycleAspect() {
        val all = listOf("9:16", "16:9", "1:1", "4:5")
        aspect = all[(all.indexOf(aspect) + 1) % all.size]
        prefs.edit().putString("aspect", aspect).apply()
        canvasView.requestLayout(); canvasView.invalidate()
        Toast.makeText(this, "Canvas $aspect", Toast.LENGTH_SHORT).show()
    }

    private fun addOverlay(o: Overlay) {
        o.x = 12f + list.size * 3f; o.y = 12f + list.size * 3f
        list.add(o); render(o); selected = list.size; persist(); editSheet(list.size - 1)
    }

    private fun addSheet() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: Dialog
        fun item(icon: Int, name: String, f: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(16), 0, dp(16))
            addView(ImageView(context).apply { setImageResource(icon); setColorFilter(Color.WHITE) }, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(TextView(context).apply { text = name; setTextColor(Color.WHITE); textSize = 21f }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(18) })
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_plus); setColorFilter(Ui.MUTED) }, LinearLayout.LayoutParams(dp(30), dp(30)))
            setOnClickListener { d.dismiss(); f() }
        }
        col.addView(item(R.drawable.ic_chat, "Chat") { Toast.makeText(this, "Chat needs a connected channel. Coming next.", Toast.LENGTH_LONG).show() })
        col.addView(item(R.drawable.ic_text, "Text") { addOverlay(Overlay("text", "Your text")) })
        col.addView(item(R.drawable.ic_globe, "Web link bar") { addOverlay(Overlay("url", "yoursite.com", size = 40f)) })
        col.addView(item(R.drawable.ic_image, "Image") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), 7) })
        col.addView(item(R.drawable.ic_person, "Subscriber badge") { addOverlay(Overlay("subs", "1.2K", "SUBSCRIBERS", size = 36f)) })
        col.addView(item(R.drawable.ic_qr, "QR code") { addOverlay(Overlay("qr", "https://", size = 24f)) })
        d = Ui.sheet(this, "Add source", col); d.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 7 || res != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val o = Overlay("image", imageUri = uri.toString(), size = 30f)
        o.x = 12f; o.y = 12f; list.add(o); render(o); selected = list.size; persist()
    }

    private fun editSheet(index: Int) {
        val o = list.getOrNull(index) ?: return
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun field(hint: String, get: () -> String, set: (String) -> Unit) = EditText(this).apply {
            this.hint = hint; setText(get()); setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Ui.MUTED); textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT; background = Ui.round(context, Ui.ROW, 14); setPadding(dp(16), dp(14), dp(16), dp(14))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { set(s.toString()); render(o); canvasView.invalidate() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        when (o.type) {
            "text" -> col.addView(field("Text", { o.text }) { o.text = it })
            "url" -> col.addView(field("Website / link", { o.text }) { o.text = it })
            "subs" -> { col.addView(field("Count (e.g. 12.3K)", { o.text }) { o.text = it }); col.addView(field("Label", { o.label }) { o.label = it }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }) }
            "qr" -> col.addView(field("Link to encode (https://…)", { o.text }) { o.text = it })
        }
        lateinit var d: Dialog
        col.addView(TextView(this).apply { text = "Delete source"; setTextColor(Color.parseColor("#FF5A5F")); textSize = 17f; gravity = Gravity.CENTER
            background = Ui.round(context, Ui.ROW, 14); setPadding(0, dp(14), 0, dp(14))
            setOnClickListener { list.removeAt(index); bmps.remove(o); selected = -1; persist(); d.dismiss() } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        d = Ui.sheet(this, "Edit source", col)
        d.setOnDismissListener { persist() }
        d.show()
    }

    private fun layersSheet() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: Dialog
        fun line(name: String, enabled: Boolean, onEye: (() -> Unit)?, onUp: (() -> Unit)?, onDel: (() -> Unit)?) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(10))
            addView(TextView(context).apply { text = name; setTextColor(if (enabled) Color.WHITE else Ui.MUTED); textSize = 18f }, LinearLayout.LayoutParams(0, -2, 1f))
            fun ib(res: Int, f: (() -> Unit)?) { if (f != null) addView(ImageView(context).apply { setImageResource(res); setColorFilter(Color.WHITE); setPadding(dp(9), dp(9), dp(9), dp(9))
                setOnClickListener { f(); d.dismiss(); layersSheet() } }, LinearLayout.LayoutParams(dp(44), dp(44))) }
            ib(R.drawable.ic_eye, onEye); ib(R.drawable.ic_arrow_up, onUp); ib(R.drawable.ic_trash, onDel)
        }
        for (i in list.indices.reversed()) {
            val o = list[i]
            val name = when (o.type) { "text" -> "Text: ${o.text}"; "url" -> "Link: ${o.text}"; "subs" -> "Subs: ${o.text}"; "qr" -> "QR code"; else -> "Image" }
            col.addView(line(name, o.enabled, { o.enabled = !o.enabled; persist() },
                if (i < list.size - 1) ({ list.removeAt(i); list.add(i + 1, o); persist() }) else null,
                { list.removeAt(i); bmps.remove(o); selected = -1; persist() }))
        }
        col.addView(line("Screen capture", true, null, null, null))
        d = Ui.sheet(this, "Layers", col); d.show()
    }

    private fun layoutSheet() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: Dialog
        fun item(label: String, value: String, f: () -> Unit) = col.addView(Ui.row(this, R.drawable.ic_grid, label, value) { d.dismiss(); f() })
        item("Screen capture", "Fit whole screen") { Scene.mode = "fit"; Scene.zoom = 1f; Scene.cx = .5f; Scene.cy = .5f; persist() }
        item("Screen capture", "Fill the frame") { Scene.mode = "fill"; Scene.zoom = 1f; Scene.cx = .5f; Scene.cy = .5f; persist() }
        item("Capture orientation", if (capLandscape) "Landscape" else "Portrait") {
            capLandscape = !capLandscape; prefs.edit().putBoolean("capLand", capLandscape).apply(); Scene.mode = "fit"; persist() }
        d = Ui.sheet(this, "Layout", col); d.show()
    }
}
