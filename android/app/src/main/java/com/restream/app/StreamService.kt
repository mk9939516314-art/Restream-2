package com.restream.app

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.library.generic.GenericStream
import com.pedro.library.util.BitrateAdapter

/**
 * Foreground service: screen capture (GPU zoom/pan) + clean mic/game mix -> H.264/AAC -> RTMP/RTMPS,
 * overlays drawn by OpenGL, adaptive bitrate, auto-reconnect and a compact floating control bar.
 */
class StreamService : Service(), ConnectChecker {
    private val main = Handler(Looper.getMainLooper())
    private var stream: GenericStream? = null
    private var projection: MediaProjection? = null
    private var mix: ProMixSource? = null
    private var adapter: BitrateAdapter? = null
    private var abr = true
    private var wake: PowerManager.WakeLock? = null
    private var stopping = false
    private var started = false
    private var targetBitrate = 0
    private var lastDropped = 0L
    private var overlaysVisible = true
    private var streamW = 1280
    private var streamH = 720
    private var micMuted = false
    private var micGainSaved = 1.5f

    private val prefs get() = getSharedPreferences("rs", MODE_PRIVATE)
    private fun setStatus(s: String) = prefs.edit().putString("status", s).apply()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopAll(); return START_NOT_STICKY }
            ACTION_OVERLAYS -> { Scene.load(this); applyOverlays(); return START_NOT_STICKY }
            ACTION_PANEL -> { if (started) showPanel(); return START_NOT_STICKY }
        }
        if (started) return START_NOT_STICKY
        val url = intent?.getStringExtra("url")
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        if (intent == null || url == null || data == null) { stopAll(); return START_NOT_STICKY }
        started = true
        startForegroundCompat()
        setStatus("Connecting…")
        try { startPipeline(intent, url, code, data) }
        catch (e: Exception) { android.util.Log.e("RESTREAM", "start failed", e); setStatus("Error: ${e.message ?: e.javaClass.simpleName}"); stopAll() }
        return START_NOT_STICKY
    }

    private fun bitrateFor(long: Int) = when {
        long >= 3840 -> 20_000_000; long >= 2560 -> 12_000_000; long >= 1920 -> 6_000_000
        long >= 1280 -> 3_000_000; else -> 1_200_000 }

    private fun startPipeline(i: Intent, url: String, code: Int, data: Intent) {
        val long = i.getIntExtra("long", 1280)
        val fps = i.getIntExtra("fps", 30)
        val bitrate = i.getIntExtra("bitrate", 3_000_000)
        val aspect = i.getStringExtra("aspect") ?: "9:16"
        val kf = i.getIntExtra("kf", 2)
        val audioMode = i.getStringExtra("audio") ?: "mix"
        abr = i.getBooleanExtra("abr", true)

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val portrait = aspect == "9:16" || aspect == "4:5"
        val ratioA = when (aspect) { "1:1" -> 1; "4:5" -> 5; else -> 16 }
        val ratioB = when (aspect) { "1:1" -> 1; "4:5" -> 4; else -> 9 }
        fun hFor(w: Int) = ((w * ratioB / ratioA) / 2) * 2

        val mp = (getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).getMediaProjection(code, data)
        projection = mp
        val s = GenericStream(baseContext, this, NoVideoSource(), MicrophoneSource())
        s.getGlInterface().setForceRender(true, 30)
        stream = s

        // Quality ladder: requested profile first, then step down so low-end phones still go live.
        val ladder = mutableListOf(Triple(long, fps, bitrate))
        if (fps > 30) ladder.add(Triple(long, 30, (bitrate * 0.7).toInt()))
        for (l in listOf(3840, 2560, 1920, 1280, 854)) if (l < long) ladder.add(Triple(l, 30, bitrateFor(l)))
        var ok = false
        var used = ladder[0]
        for (cand in ladder) {
            val w = cand.first; val h = hFor(w)
            ok = try { s.prepareVideo(w, h, cand.third, fps = cand.second, iFrameInterval = kf, rotation = if (portrait) 90 else 0) }
            catch (_: IllegalArgumentException) { false }
            if (ok) { used = cand; break }
        }
        if (!ok) throw IllegalStateException("This device cannot encode the selected quality")
        targetBitrate = used.third
        val shortSide = hFor(used.first)
        streamW = if (portrait) shortSide else used.first
        streamH = if (portrait) used.first else shortSide
        s.getGlInterface().setCameraOrientation(0)

        if (!s.prepareAudio(48000, true, 160_000, echoCanceler = false, noiseSuppressor = false))
            throw IllegalStateException("Audio encoder not supported")

        Scene.load(this)
        s.changeVideoSource(SceneSource(applicationContext, mp, object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopAll() } }
        }))
        if (Build.VERSION.SDK_INT >= 29) {
            val m = ProMixSource(mp)
            mix = m
            when (audioMode) {
                "game" -> { m.micGain = 0f; m.gameGain = 1f }
                "mic" -> { m.micGain = 1.5f; m.gameGain = 0f }
                "off" -> { m.micGain = 0f; m.gameGain = 0f }
                else -> { m.micGain = 1.5f; m.gameGain = 1f }
            }
            micGainSaved = if (m.micGain > 0f) m.micGain else 1.5f
            s.changeAudioSource(m)
        }
        prefs.edit().putString("info", "${streamW}x$streamH ${used.second}fps ${used.third / 1000} kbps").apply()

        if (abr) {
            val a = BitrateAdapter(object : BitrateAdapter.Listener {
                override fun onBitrateAdapted(bitrate: Int) { try { stream?.setVideoBitrateOnFly(bitrate) } catch (_: Exception) {} }
            })
            a.setMaxBitrate(used.third); adapter = a
        }
        s.getStreamClient().setReTries(20)
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "restream:live").apply { acquire() }
        s.startStream(url)
        applyOverlays()
        showPanel()
        main.post(tick)
    }

    // ---------------- overlays rendered into the stream ----------------
    private fun applyOverlays() {
        val s = stream ?: return
        try {
            s.getGlInterface().clearFilters()
            if (!overlaysVisible) return
            for (o in OverlayStore.load(this)) {
                if (!o.enabled) continue
                val bmp = OverlayRenderer.render(this, o) ?: continue
                val f = ImageObjectFilterRender()
                s.getGlInterface().addFilter(f)
                f.setImage(bmp)
                val sx = o.size.coerceIn(3f, 100f)
                val sy = (sx * streamW * bmp.height / (bmp.width.toFloat() * streamH)).coerceAtMost(100f)
                f.setScale(sx, sy)
                f.setPosition(o.x.coerceIn(0f, (100f - sx).coerceAtLeast(0f)), o.y.coerceIn(0f, (100f - sy).coerceAtLeast(0f)))
            }
        } catch (_: Exception) {}
    }

    // ---------------- compact floating control bar ----------------
    private val INK = Color.parseColor("#EB0E1117")
    private val LINE = Color.parseColor("#2A3140")
    private val ACC = Color.parseColor("#FF5A36")
    private val MUTED = Color.parseColor("#8B95A7")
    private val GOOD = Color.parseColor("#2ECC71")
    private var wmRoot: LinearLayout? = null
    private var wmLp: WindowManager.LayoutParams? = null
    private var bubble: LinearLayout? = null
    private var card: LinearLayout? = null
    private var bubbleTime: TextView? = null
    private var cardTime: TextView? = null
    private var dot: View? = null
    private var kbpsTv: TextView? = null
    private var signalIv: ImageView? = null
    private var stopArmed = false
    private var actionsRow: LinearLayout? = null
    private var contentBox: FrameLayout? = null
    private var currentPage = -1

    private fun roundBg(c: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun View.pressFx() = setOnTouchListener { v, e ->
        when (e.action) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        false
    }
    private fun small(res: Int, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(res); setColorFilter(Color.WHITE); setPadding(dp(7), dp(7), dp(7), dp(7))
        setOnClickListener { onClick() }; pressFx()
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(2) }
    }
    private fun circle(res: Int, bg: Int, onClick: (ImageView) -> Unit) = ImageView(this).apply {
        setImageResource(res); setColorFilter(Color.WHITE); setPadding(dp(11), dp(11), dp(11), dp(11))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }
        setOnClickListener { onClick(this) }; pressFx()
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(8) }
    }
    private fun slider(label: String, iconRes: Int, start: Int, max: Int, onChange: (Int) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = label; setTextColor(Color.WHITE); textSize = 13f })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(ImageView(context).apply { setImageResource(iconRes); setColorFilter(MUTED) }, LinearLayout.LayoutParams(dp(22), dp(22)))
                addView(SeekBar(context).apply {
                    this.max = max; progress = start
                    progressTintList = ColorStateList.valueOf(Color.WHITE); thumbTintList = ColorStateList.valueOf(Color.WHITE)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { if (u) onChange(p) }
                        override fun onStartTrackingTouch(s: SeekBar) {}
                        override fun onStopTrackingTouch(s: SeekBar) {}
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            })
        }

    private fun setFocusable(on: Boolean) {
        val lp = wmLp ?: return; val r = wmRoot ?: return
        lp.flags = if (on) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(r, lp) } catch (_: Exception) {}
    }

    private fun showPanel() {
        if (!Settings.canDrawOverlays(this)) return
        if (wmRoot != null) { expand(); return }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // collapsed pill
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(14), dp(8)); background = roundBg(INK, 22, LINE)
        }
        dot = View(this).apply { background = roundBg(Color.parseColor("#FF4D4D"), 6); layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(8) } }
        bubbleTime = TextView(this).apply { text = "00:00"; setTextColor(Color.WHITE); textSize = 13f; setTypeface(typeface, Typeface.BOLD) }
        b.addView(dot); b.addView(bubbleTime)
        ValueAnimator.ofFloat(1f, 0.25f).apply { duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { dot?.alpha = it.animatedValue as Float }; start() }
        bubble = b

        // expanded card: header bar + round action buttons + one content page
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(12), dp(14))
            background = roundBg(INK, 26, LINE); visibility = View.GONE
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(View(this).apply { background = roundBg(Color.parseColor("#FF4D4D"), 6) }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
        cardTime = TextView(this).apply { text = "00:00"; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD) }
        head.addView(cardTime)
        head.addView(ImageView(this).apply { setImageResource(R.drawable.ic_person); setColorFilter(Color.WHITE) }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(12) })
        head.addView(TextView(this).apply { text = "0"; setTextColor(Color.WHITE); textSize = 14f }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        signalIv = ImageView(this).apply { setImageResource(R.drawable.ic_signal); setColorFilter(GOOD) }
        head.addView(signalIv, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginStart = dp(12) })
        kbpsTv = TextView(this).apply { text = "0 kbps"; setTextColor(Color.WHITE); textSize = 14f }
        head.addView(kbpsTv, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(small(R.drawable.ic_grid) { actionsRow?.let { it.visibility = if (it.visibility == View.VISIBLE) View.GONE else View.VISIBLE } })
        head.addView(small(R.drawable.ic_minus) { collapse() })
        head.addView(small(R.drawable.ic_close) { closePanel() })
        c.addView(head)

        val pages = listOf(buildMixerPage(), buildChatPage(), buildScenePage(), buildTextPage())
        val box = FrameLayout(this).apply { visibility = View.GONE }
        pages.forEach { it.visibility = View.GONE; box.addView(it) }
        contentBox = box
        fun openPage(i: Int) {
            if (currentPage == i) { currentPage = -1; box.visibility = View.GONE; setFocusable(false); return }
            currentPage = i
            box.visibility = View.VISIBLE
            pages.forEachIndexed { k, p -> p.visibility = if (k == i) View.VISIBLE else View.GONE }
            pages[i].alpha = 0f; pages[i].animate().alpha(1f).setDuration(160).start()
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actions.addView(circle(R.drawable.ic_stop, Color.parseColor("#FF2D55")) { v ->
            if (!stopArmed) { stopArmed = true; v.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start()
                Toast.makeText(this, "Tap again to stop the stream", Toast.LENGTH_SHORT).show()
                main.postDelayed({ stopArmed = false; v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }, 3000) }
            else stopAll()
        })
        val grey = Color.parseColor("#3A3A3C")
        actions.addView(circle(R.drawable.ic_chat, grey) { openPage(1) })
        actions.addView(circle(R.drawable.ic_tune, grey) { openPage(0) })
        actions.addView(circle(R.drawable.ic_zoom, grey) { openPage(2) })
        actions.addView(circle(R.drawable.ic_text, grey) { openPage(3) })
        actions.addView(circle(R.drawable.ic_eye, grey) { v ->
            overlaysVisible = !overlaysVisible; applyOverlays(); v.alpha = if (overlaysVisible) 1f else 0.45f })
        actionsRow = actions
        c.addView(actions, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        c.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        card = c

        root.addView(b); root.addView(c, LinearLayout.LayoutParams(dp(330), -2).apply { topMargin = dp(6) })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(-2, -2, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; x = dp(10); y = dp(40); softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        val drag = View.OnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - tx) > dp(6) || Math.abs(e.rawY - ty) > dp(6)) moved = true
                    if (moved) { lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                        try { wm.updateViewLayout(root, lp) } catch (_: Exception) {} }
                }
                MotionEvent.ACTION_UP -> if (!moved && v === b) expand()
            }
            true
        }
        b.setOnTouchListener(drag); head.setOnTouchListener(drag)
        try { wm.addView(root, lp); wmRoot = root; wmLp = lp } catch (_: Exception) { return }
        root.alpha = 0f; root.animate().alpha(1f).setDuration(220).start()
    }

    private fun expand() {
        val c = card ?: return
        if (c.visibility == View.VISIBLE) return
        bubble?.visibility = View.GONE
        c.visibility = View.VISIBLE; c.scaleX = 0.92f; c.scaleY = 0.92f; c.alpha = 0f; c.pivotX = 0f; c.pivotY = 0f
        c.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(220).setInterpolator(OvershootInterpolator(0.8f)).start()
    }
    private fun collapse() {
        val c = card ?: return
        setFocusable(false)
        c.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(150).withEndAction { c.visibility = View.GONE; bubble?.visibility = View.VISIBLE }.start()
    }
    private fun closePanel() {
        val r = wmRoot ?: return
        r.animate().alpha(0f).setDuration(160).withEndAction { hidePanel() }.start()
    }
    private fun hidePanel() {
        wmRoot?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {} }
        wmRoot = null; wmLp = null; bubble = null; card = null; contentBox = null; currentPage = -1
    }

    private fun buildMixerPage(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(slider("Microphone Input", R.drawable.ic_mic, ((mix?.micGain ?: 1.5f) * 100).toInt().coerceIn(0, 300), 300) { p ->
            micMuted = false; mix?.micGain = p / 100f; micGainSaved = p / 100f })
        addView(slider("App Audio", R.drawable.ic_play, ((mix?.gameGain ?: 1f) * 100).toInt().coerceIn(0, 300), 300) { p -> mix?.gameGain = p / 100f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        addView(TextView(context).apply { text = "App Audio is the game / app sound. Microphone Input is your voice."; setTextColor(MUTED); textSize = 11f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    private fun buildChatPage(): View = TextView(this).apply {
        text = "No channel available\nto display chat."; setTextColor(MUTED); textSize = 14f; gravity = Gravity.CENTER
        setPadding(0, dp(28), 0, dp(28))
    }

    private fun buildScenePage(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        fun pb(t: String, f: () -> Unit) = TextView(context).apply { text = t; setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD); background = roundBg(LINE, 12); setPadding(0, dp(10), 0, dp(10)); pressFx(); setOnClickListener { f() } }
        val zoomS = slider("Zoom into screen", R.drawable.ic_zoom, ((Scene.zoom - 1f) / 3f * 100).toInt().coerceIn(0, 100), 100) { p -> Scene.set(z = 1f + 3f * p / 100f); Scene.save(this@StreamService) }
        val xS = slider("Move left / right", R.drawable.ic_expand, (Scene.cx * 100).toInt(), 100) { p -> Scene.set(x = p / 100f); Scene.save(this@StreamService) }
        val yS = slider("Move up / down", R.drawable.ic_expand, (Scene.cy * 100).toInt(), 100) { p -> Scene.set(y = p / 100f); Scene.save(this@StreamService) }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pb("Fit screen") { Scene.mode = "fit"; Scene.zoom = 1f; Scene.cx = 0.5f; Scene.cy = 0.5f; Scene.save(this@StreamService); Scene.onChange?.invoke() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pb("Fill frame") { Scene.mode = "fill"; Scene.zoom = 1f; Scene.cx = 0.5f; Scene.cy = 0.5f; Scene.save(this@StreamService); Scene.onChange?.invoke() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        addView(row); addView(zoomS, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        addView(xS, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        addView(yS, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        addView(TextView(context).apply { text = "To move and resize the screen box freely, open Studio in the app."; setTextColor(MUTED); textSize = 11f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    private fun buildTextPage(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val list = OverlayStore.load(this@StreamService)
        if (list.isEmpty()) addView(TextView(context).apply { text = "No sources yet. Add text, links, QR codes and pictures in Studio."; setTextColor(MUTED); textSize = 12f })
        var pending: Runnable? = null
        list.forEachIndexed { i, o ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(context).apply { text = when (o.type) { "text" -> "Text"; "url" -> "Link"; "subs" -> "Subs"; "qr" -> "QR"; else -> "Pic" }
                setTextColor(MUTED); textSize = 11f }, LinearLayout.LayoutParams(dp(36), -2))
            if (o.type != "image") {
                row.addView(EditText(context).apply {
                    setText(o.text); setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(MUTED); textSize = 13f
                    inputType = InputType.TYPE_CLASS_TEXT; background = roundBg(Color.parseColor("#12161D"), 10, LINE)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    setOnTouchListener { v, e -> if (e.action == MotionEvent.ACTION_DOWN) { setFocusable(true); v.requestFocus() }; false }
                    addTextChangedListener(object : TextWatcher {
                        override fun afterTextChanged(s: Editable?) {
                            o.text = s.toString(); pending?.let { main.removeCallbacks(it) }
                            pending = Runnable { OverlayStore.save(this@StreamService, list); applyOverlays() }
                            main.postDelayed(pending!!, 500)
                        }
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f))
            } else row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            row.addView(Switch(context).apply {
                isChecked = o.enabled; thumbTintList = ColorStateList.valueOf(Color.WHITE); trackTintList = ColorStateList.valueOf(if (o.enabled) ACC else LINE)
                setOnCheckedChangeListener { v, c -> o.enabled = c; (v as Switch).trackTintList = ColorStateList.valueOf(if (c) ACC else LINE)
                    OverlayStore.save(this@StreamService, list); applyOverlays() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (i == 0) 0 else 8) })
        }
    }

    // ---------------- stats / health ----------------
    private val tick = object : Runnable {
        override fun run() {
            if (stopping) return
            val since = prefs.getLong("since", 0L)
            val live = prefs.getString("status", "") == "LIVE"
            val timeText = if (live && since > 0) {
                val sec = (System.currentTimeMillis() - since) / 1000
                if (sec >= 3600) String.format("%d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60) else String.format("%02d:%02d", sec / 60, sec % 60)
            } else prefs.getString("status", "…") ?: "…"
            bubbleTime?.text = timeText; cardTime?.text = timeText
            try {
                val c = stream?.getStreamClient()
                val dropped = c?.getDroppedVideoFrames() ?: 0L
                val newDrops = (dropped - lastDropped).coerceAtLeast(0); lastDropped = dropped
                val kbps = prefs.getLong("bitrate", 0) / 1000
                val bad = (c?.hasCongestion() == true) || newDrops > 3
                kbpsTv?.text = "$kbps kbps"
                signalIv?.setColorFilter(if (bad) Color.parseColor("#F1C40F") else GOOD)
                dot?.background = roundBg(if (bad) Color.parseColor("#F1C40F") else Color.parseColor("#FF4D4D"), 6)
            } catch (_: Exception) {}
            main.postDelayed(this, 1000)
        }
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel("live", "Live stream", NotificationManager.IMPORTANCE_LOW))
        fun pi(a: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, StreamService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "live") else Notification.Builder(this)
        val n = b.setContentTitle("RESTREAM is live").setContentText("Controls opens the floating bar")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .addAction(Notification.Action.Builder(null, "Controls", pi(ACTION_PANEL, 2)).build())
            .addAction(Notification.Action.Builder(null, "Stop", pi(ACTION_STOP, 1)).build())
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (Build.VERSION.SDK_INT >= 30) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, n, t)
        } else startForeground(1, n)
    }

    private fun stopAll() {
        if (stopping) return
        stopping = true
        try { stream?.let { if (it.isStreaming) it.stopStream() } } catch (_: Exception) {}
        try { stream?.release() } catch (_: Exception) {}
        stream = null; mix = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        hidePanel()
        main.removeCallbacksAndMessages(null)
        if (prefs.getString("status", "")?.startsWith("Error") != true) setStatus("Offline")
        prefs.edit().putLong("bitrate", 0).putLong("since", 0).apply()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }

    // ---------------- ConnectChecker ----------------
    override fun onConnectionStarted(url: String) { setStatus("Connecting…") }
    override fun onConnectionSuccess() {
        prefs.edit().putLong("since", System.currentTimeMillis()).apply(); setStatus("LIVE")
    }
    override fun onConnectionFailed(reason: String) {
        val client = stream?.getStreamClient()
        if (client != null && !stopping && client.reTry(4000, reason)) { setStatus("Reconnecting…"); return }
        setStatus("Error: $reason"); stopAll()
    }
    override fun onNewBitrate(bitrate: Long) {
        prefs.edit().putLong("bitrate", bitrate).apply()
        if (abr) try { adapter?.adaptBitrate(bitrate, stream?.getStreamClient()?.hasCongestion() ?: false) } catch (_: Exception) {}
    }
    override fun onDisconnect() { if (!stopping) setStatus("Offline") }
    override fun onAuthError() { setStatus("Error: stream key rejected"); stopAll() }
    override fun onAuthSuccess() {}

    companion object {
        const val ACTION_STOP = "com.restream.app.STOP"
        const val ACTION_OVERLAYS = "com.restream.app.OVERLAYS"
        const val ACTION_PANEL = "com.restream.app.PANEL"
    }
}
