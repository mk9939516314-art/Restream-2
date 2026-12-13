package com.restream.app

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Canvas editor. One finger moves, two fingers pinch to resize and twist to rotate.
 * Changes reach a running stream immediately.
 */
class StudioActivity : CaptureActivity() {
    private lateinit var list: MutableList<Layer>
    private lateinit var canvasView: StudioCanvas
    private var selected: Layer? = null
    private var capLandscape = false
    private fun dp(n: Int) = Ui.dp(this, n)
    private val prefs by lazy { Quality.prefs(this) }

    private fun aspectValue(): Float = when (Quality.aspect(this)) { "16:9" -> 16f / 9f; "1:1" -> 1f; "4:5" -> 0.8f; else -> 9f / 16f }
    private fun sourceAspect(): Float {
        val dm = resources.displayMetrics
        val l = maxOf(dm.widthPixels, dm.heightPixels).toFloat(); val s = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        return if (capLandscape) l / s else s / l
    }

    inner class StudioCanvas(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private var lastX = 0f; private var lastY = 0f
        private var lastDist = 0f; private var lastAngle = 0f
        private var rawW = 0f; private var rawX = 0f; private var rawY = 0f; private var rawRot = 0f
        private var changed = false; private var downOnSelected = false; private var downTime = 0L; private var multi = false

        override fun onMeasure(w: Int, h: Int) {
            val aw = MeasureSpec.getSize(w).toFloat(); val ah = MeasureSpec.getSize(h).toFloat()
            val r = aspectValue()
            val cw = minOf(aw, ah * r); setMeasuredDimension(cw.toInt(), (cw / r).toInt())
        }

        private fun aspectOf(l: Layer): Float? =
            if (l.type == "screen") sourceAspect() else LayerRenderer.bitmap(context, l)?.let { it.width.toFloat() / it.height }
        private fun boxOf(l: Layer): FloatArray? = aspectOf(l)?.let { l.box(it, width.toFloat(), height.toFloat()) }

        override fun onDraw(cv: Canvas) {
            cv.drawColor(Color.BLACK)
            for (l in list) {
                if (!l.visible) continue
                val b = boxOf(l) ?: continue
                val r = RectF(b[0] - b[2] / 2, b[1] - b[3] / 2, b[0] + b[2] / 2, b[1] + b[3] / 2)
                cv.save(); cv.rotate(l.rot, b[0], b[1])
                if (l.type == "screen") {
                    p.shader = LinearGradient(r.left, r.top, r.right, r.bottom, Color.parseColor("#2E3A66"), Color.parseColor("#171D36"), Shader.TileMode.CLAMP)
                    cv.drawRect(r, p); p.shader = null
                    p.color = Color.WHITE; p.textAlign = Paint.Align.CENTER; p.textSize = dp(13).toFloat()
                    cv.drawText("Screen capture", b[0], b[1], p)
                    p.textSize = dp(11).toFloat(); p.color = Ui.MUTED
                    cv.drawText(if (capLandscape) "Landscape game" else "Portrait app", b[0], b[1] + dp(18), p)
                } else LayerRenderer.bitmap(context, l)?.let { p.color = Color.WHITE; cv.drawBitmap(it, null, r, p) }
                if (l === selected) {
                    p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat(); p.color = Ui.ACC
                    p.pathEffect = if (l.locked) DashPathEffect(floatArrayOf(dp(8).toFloat(), dp(6).toFloat()), 0f) else null
                    cv.drawRect(r, p); p.pathEffect = null; p.style = Paint.Style.FILL
                }
                cv.restore()
            }
        }

        private fun hit(x: Float, y: Float): Layer? = list.asReversed().firstOrNull { l ->
            val b = if (l.visible) boxOf(l) else null
            if (b == null) false else {
                val a = Math.toRadians(-l.rot.toDouble()); val dx = x - b[0]; val dy = y - b[1]
                val lx = dx * cos(a) - dy * sin(a); val ly = dx * sin(a) + dy * cos(a)
                abs(lx) <= b[2] / 2 && abs(ly) <= b[3] / 2
            }
        }

        private fun begin(l: Layer) {
            if (l.locked) return
            val a = aspectOf(l) ?: return
            l.makeFree(a, width.toFloat(), height.toFloat())
            rawX = l.cx; rawY = l.cy; rawW = l.w; rawRot = l.rot
        }

        /** Apply finger movement; values snap to the centre and to right angles. */
        private fun move(l: Layer, dx: Float, dy: Float, scale: Float, turn: Float) {
            if (l.locked) return
            rawX += dx / width; rawY += dy / height
            rawW = (rawW * scale).coerceIn(0.05f, 6f); rawRot += turn
            l.cx = if (abs(rawX - 0.5f) < 0.015f) 0.5f else rawX.coerceIn(-0.5f, 1.5f)
            l.cy = if (abs(rawY - 0.5f) < 0.01f) 0.5f else rawY.coerceIn(-0.5f, 1.5f)
            l.w = if (abs(rawW - 1f) < 0.025f) 1f else rawW
            val right = Math.round(rawRot / 90f) * 90f
            l.rot = if (abs(rawRot - right) < 4f) right else rawRot
            changed = true
            Scene.publish(list); invalidate()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y; changed = false; multi = false; downTime = e.eventTime
                    val h = hit(e.x, e.y)
                    downOnSelected = h != null && h === selected
                    selected = h
                    h?.let { begin(it) }
                    invalidate()
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                    multi = true
                    lastDist = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
                    lastAngle = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
                    lastX = (e.getX(0) + e.getX(1)) / 2; lastY = (e.getY(0) + e.getY(1)) / 2
                    if (selected == null) { selected = hit(lastX, lastY); selected?.let { begin(it) }; invalidate() }
                }
                MotionEvent.ACTION_MOVE -> {
                    val l = selected ?: return true
                    if (e.pointerCount >= 2) {
                        val dist = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
                        val angle = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
                        val mx = (e.getX(0) + e.getX(1)) / 2; val my = (e.getY(0) + e.getY(1)) / 2
                        var turn = angle - lastAngle
                        if (turn > 180) turn -= 360; if (turn < -180) turn += 360
                        move(l, mx - lastX, my - lastY, if (lastDist > 1f) dist / lastDist else 1f, turn)
                        lastDist = dist; lastAngle = angle; lastX = mx; lastY = my
                    } else if (changed || hypot(e.x - lastX, e.y - lastY) > dp(4)) {
                        move(l, e.x - lastX, e.y - lastY, 1f, 0f); lastX = e.x; lastY = e.y
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> if (e.pointerCount == 2) {
                    val keep = if (e.actionIndex == 0) 1 else 0
                    lastX = e.getX(keep); lastY = e.getY(keep)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (changed) persist()
                    else if (e.actionMasked == MotionEvent.ACTION_UP && downOnSelected && !multi && e.eventTime - downTime < 300) selected?.let { editSheet(it) }
                }
            }
            return true
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        list = Scene.load(this)
        capLandscape = prefs.getBoolean("capLand", false)
        val root = Ui.column(this)
        val top = Ui.line(this).apply { setPadding(dp(14), dp(10), dp(14), dp(10)) }
        top.addView(Ui.icon(this, R.drawable.ic_back, 44, 11, Ui.CARD) { finish() })
        top.addView(Ui.text(this, if (intent.getBooleanExtra("golive", false)) "Stream preview" else "Studio", 19f, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        top.addView(Ui.icon(this, R.drawable.ic_rotate, 44, 11, Ui.CARD) { canvasMenu() })
        root.addView(top)

        canvasView = StudioCanvas(this)
        val stage = FrameLayout(this).apply { addView(canvasView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(dp(12), 0, dp(12), 0) })
        root.addView(Ui.text(this, "Drag to move  •  Pinch to resize  •  Twist to rotate  •  Tap again to edit", 11f, Ui.MUTED).apply { gravity = Gravity.CENTER }, Ui.lp(this, 8))

        val bar = Ui.line(this).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        fun tool(icon: Int, label: String, f: () -> Unit) = bar.addView(Ui.column(this).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4))
            addView(Ui.icon(context, icon, 46, 11, Ui.CARD))
            addView(Ui.text(context, label, 11f, Ui.MUTED), Ui.lp(context, 4, -2))
            setOnClickListener { f() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        tool(R.drawable.ic_plus, "Add") { addSheet() }
        tool(R.drawable.ic_image, "Background") { pickImage(REQ_BACKGROUND) }
        tool(R.drawable.ic_grid, "Layout") { layoutSheet() }
        tool(R.drawable.ic_layers, "Layers") { layersSheet() }
        tool(R.drawable.ic_lock, "Lock") {
            val l = selected
            if (l == null) toast("Select a source first")
            else { l.locked = !l.locked; persist(); toast(if (l.locked) "Locked" else "Unlocked") }
        }
        root.addView(bar)
        if (intent.getBooleanExtra("golive", false))
            root.addView(Ui.button(this, "●  GO LIVE") { persist(); startCapture(false) }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(12)) })
        Ui.page(this, root)
    }

    private fun persist() { Scene.save(this, list); canvasView.requestLayout(); canvasView.invalidate() }

    private fun canvasMenu() {
        val values = listOf("9:16", "16:9", "1:1", "4:5")
        val items = listOf("Canvas 9:16 portrait", "Canvas 16:9 landscape", "Canvas 1:1 square", "Canvas 4:5",
            if (capLandscape) "Preview a portrait app" else "Preview a landscape game")
        Ui.choose(this, "Canvas", items, values.indexOf(Quality.aspect(this))) { i ->
            if (i < 4) {
                if (StreamService.running) toast("Canvas shape changes after you restart the stream")
                prefs.edit().putString("aspect", values[i]).apply()
            } else { capLandscape = !capLandscape; prefs.edit().putBoolean("capLand", capLandscape).apply() }
            canvasView.requestLayout(); canvasView.invalidate()
        }
    }

    private fun add(l: Layer) { list.add(l); selected = l; persist() }

    private fun addSheet() {
        val col = Ui.column(this)
        lateinit var d: Dialog
        fun item(icon: Int, name: String, f: () -> Unit) = col.addView(Ui.line(this).apply {
            setPadding(0, dp(12), 0, dp(12))
            addView(Ui.icon(context, icon, 42, 10, Ui.ROW))
            addView(Ui.text(context, name, 17f), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
            addView(Ui.icon(context, R.drawable.ic_plus, 30, 4, tint = Ui.MUTED))
            setOnClickListener { d.dismiss(); f() }
        })
        fun text(type: String, value: String, label: String = "", w: Float) {
            val l = Layer(Layer.newId(), type, value, label, cx = 0.5f, cy = 0.18f, w = w)
            add(l); editSheet(l)
        }
        item(R.drawable.ic_image, "Picture") { pickImage(REQ_PICTURE) }
        item(R.drawable.ic_text, "Text") { text("text", "Your text", w = 0.55f) }
        item(R.drawable.ic_globe, "Web link bar") { text("url", "yoursite.com", w = 0.55f) }
        item(R.drawable.ic_person, "Subscriber badge") { text("subs", "1.2K", "SUBSCRIBERS", 0.42f) }
        item(R.drawable.ic_qr, "QR code") { text("qr", "https://", w = 0.3f) }
        d = Ui.sheet(this, "Add source", col); d.show()
    }

    private fun pickImage(req: Int) =
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), req)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_PICTURE && req != REQ_BACKGROUND) return
        val uri = data?.data ?: return
        if (res != RESULT_OK) return
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        if (req == REQ_BACKGROUND) {
            list.removeAll { it.type == "image" && it.label == "background" }
            list.add(0, Layer(Layer.newId(), "image", label = "background", uri = uri.toString(), fit = "fill", locked = true))
            selected = null; persist()
            toast("Background set behind the screen")
        } else add(Layer(Layer.newId(), "image", uri = uri.toString(), w = 0.5f, cy = 0.75f))
    }

    private fun editSheet(l: Layer) {
        val col = Ui.column(this)
        fun field(hint: String, value: String, set: (String) -> Unit) = col.addView(Ui.field(this, hint).apply {
            setText(value)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { set(s.toString()); Scene.publish(list); canvasView.invalidate() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }, Ui.lp(this, 8))
        when (l.type) {
            "text" -> field("Text", l.text) { l.text = it }
            "url" -> field("Website / link", l.text) { l.text = it }
            "subs" -> { field("Count", l.text) { l.text = it }; field("Label", l.label) { l.label = it } }
            "qr" -> field("Link to encode", l.text) { l.text = it }
        }
        lateinit var d: Dialog
        fun action(t: String, color: Int = Ui.ROW, f: () -> Unit) =
            col.addView(Ui.button(this, t, color) { f(); d.dismiss() }, Ui.lp(this, 8))
        action("Fit inside canvas") { l.fit = "fit"; l.rot = 0f }
        action("Fill canvas") { l.fit = "fill"; l.rot = 0f }
        if (l.type != "screen") action("Delete", Ui.DANGER) { list.remove(l); selected = null }
        d = Ui.sheet(this, l.title().take(30), col)
        d.setOnDismissListener { persist() }
        d.show()
    }

    private fun layersSheet() {
        val col = Ui.column(this)
        lateinit var d: Dialog
        fun redo() { persist(); d.dismiss(); layersSheet() }
        for (i in list.indices.reversed()) {
            val l = list[i]
            col.addView(Ui.line(this).apply {
                setPadding(0, dp(6), 0, dp(6))
                addView(Ui.text(context, l.title(), 15f, if (l.visible) Color.WHITE else Ui.MUTED, l === selected).apply {
                    maxLines = 1; setOnClickListener { selected = l; canvasView.invalidate(); d.dismiss() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(Ui.icon(context, R.drawable.ic_eye, 42, 9, tint = if (l.visible) Color.WHITE else Ui.MUTED) { l.visible = !l.visible; redo() })
                addView(Ui.icon(context, R.drawable.ic_arrow_up, 42, 9, tint = if (i < list.size - 1) Color.WHITE else Ui.LINE) {
                    if (i < list.size - 1) { list.removeAt(i); list.add(i + 1, l); redo() } })
                addView(Ui.icon(context, R.drawable.ic_arrow_up, 42, 9, tint = if (i > 0) Color.WHITE else Ui.LINE) {
                    if (i > 0) { list.removeAt(i); list.add(i - 1, l); redo() } }.apply { rotation = 180f })
                addView(Ui.icon(context, R.drawable.ic_trash, 42, 9, tint = if (l.type == "screen") Ui.LINE else Ui.DANGER) {
                    if (l.type != "screen") { list.remove(l); selected = null; redo() } })
            })
        }
        d = Ui.sheet(this, "Layers (top first)", col); d.show()
    }

    private fun layoutSheet() {
        Ui.choose(this, "Screen layout", Scene.presets, -1) { i -> Scene.preset(list, i); selected = list.firstOrNull { it.type == "screen" }; persist() }
    }

    companion object { private const val REQ_PICTURE = 7; private const val REQ_BACKGROUND = 8 }
}
