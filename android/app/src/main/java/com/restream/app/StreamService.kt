package com.restream.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.os.Environment
import com.pedro.library.base.recording.RecordController
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import com.pedro.common.ConnectChecker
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
            ACTION_PANEL -> { if (started) showPanel() else stopSelf(); return START_NOT_STICKY }
        }
        if (started) return START_NOT_STICKY
        val url = intent?.getStringExtra("url")
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        if (intent == null || data == null) { stopSelf(); return START_NOT_STICKY }
        started = true; stopping = false; running = true; lastDropped = 0L
        prefs.edit().remove("lastError").putString("info", "").apply()
        stage = "foreground service"
        setStatus("Connecting…")
        try { startForegroundCompat(); startPipeline(intent, url, code, data) }
        catch (e: Throwable) {
            CrashLog.save(this, stage, e)
            setStatus("Error at $stage: ${e.message ?: e.javaClass.simpleName}"); stopAll()
        }
        return START_NOT_STICKY
    }

    private fun bitrateFor(long: Int) = when {
        long >= 3840 -> 20_000_000; long >= 2560 -> 12_000_000; long >= 1920 -> 6_000_000
        long >= 1280 -> 3_000_000; else -> 1_200_000 }

    private var stage = "start"
    private var recordFile: File? = null

    private fun startPipeline(i: Intent, url: String?, code: Int, data: Intent) {
        val long = i.getIntExtra("long", 1920)
        val fps = i.getIntExtra("fps", 30)
        val bitrate = i.getIntExtra("bitrate", 6_000_000)
        val aspect = i.getStringExtra("aspect") ?: "9:16"
        val kf = i.getIntExtra("kf", 2)
        var audioMode = i.getStringExtra("audio") ?: "mix"
        abr = i.getBooleanExtra("abr", true) && url != null

        val portrait = aspect == "9:16" || aspect == "4:5"
        val ratioA = when (aspect) { "1:1" -> 1; "4:5" -> 5; else -> 16 }
        val ratioB = when (aspect) { "1:1" -> 1; "4:5" -> 4; else -> 9 }
        fun hFor(w: Int) = ((w * ratioB / ratioA) / 2) * 2

        stage = "screen permission"
        val mp = checkNotNull((getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).getMediaProjection(code, data)) {
            "Android did not grant screen capture. Please try again." }
        projection = mp
        stage = "create streamer"
        val s = GenericStream(baseContext, this, NoVideoSource(), MicrophoneSource())
        s.getGlInterface().setForceRender(true, 30)
        stream = s

        // Quality ladder: requested profile first, then step down so low-end phones still go live.
        stage = "video encoder"
        val ladder = mutableListOf(Triple(long, fps, bitrate))
        if (fps > 30) ladder.add(Triple(long, 30, (bitrate * 0.7).toInt()))
        for (l in listOf(2560, 1920, 1280, 854)) if (l < long) ladder.add(Triple(l, 30, bitrateFor(l)))
        var ok = false
        var used = ladder[0]
        for (cand in ladder) {
            val w = cand.first; val h = hFor(w)
            ok = try { s.prepareVideo(w, h, cand.third, fps = cand.second, iFrameInterval = kf, rotation = if (portrait) 90 else 0) }
            catch (e: Exception) { CrashLog.save(this, "encoder ${w}x$h", e); false }
            if (ok) { used = cand; break }
        }
        check(ok) { "This phone cannot encode the selected quality" }
        targetBitrate = used.third
        val shortSide = hFor(used.first)
        streamW = if (portrait) shortSide else used.first
        streamH = if (portrait) used.first else shortSide
        s.getGlInterface().setCameraOrientation(0)

        stage = "audio encoder"
        check(s.prepareAudio(48000, true, 160_000, echoCanceler = false, noiseSuppressor = false)) { "Audio encoder not supported" }

        stage = "video source"
        Scene.hideScreen = false
        Scene.load(this)
        s.changeVideoSource(Compositor(applicationContext, mp, object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopAll() } }
        }))

        stage = "audio source"
        if (Build.VERSION.SDK_INT >= 29 && audioMode != "mic") {
            if (gameAudioWorks(mp)) {
                val m = ProMixSource(mp)
                mix = m
                when (audioMode) {
                    "game" -> { m.micGain = 0f; m.gameGain = 1f }
                    "off" -> { m.micGain = 0f; m.gameGain = 0f }
                    else -> { m.micGain = 1.5f; m.gameGain = 1f }
                }
                micGainSaved = if (m.micGain > 0f) m.micGain else 1.5f
                s.changeAudioSource(m)
            } else {
                Toast.makeText(this, "This phone blocks game sound capture. Using mic only.", Toast.LENGTH_LONG).show()
                audioMode = "mic"
            }
        }
        micMuted = false
        if (audioMode == "off") (s.audioSource as? MicrophoneSource)?.mute()
        prefs.edit().putString("info", "${streamW}x$streamH ${used.second}fps ${used.third / 1000} kbps").apply()

        if (abr) {
            val a = BitrateAdapter(object : BitrateAdapter.Listener {
                override fun onBitrateAdapted(bitrate: Int) { try { stream?.setVideoBitrateOnFly(bitrate) } catch (_: Exception) {} }
            })
            a.setMaxBitrate(used.third); adapter = a
        }
        stage = "GPU setup"
        startGpu(s)
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "restream:live").apply { acquire() }
        if (url != null) {
            stage = "connect"
            s.getStreamClient().setReTries(20)
            s.startStream(url)
        } else {
            stage = "record"
            toggleRecord()
            check(recordFile != null) { "Could not start recording" }
            prefs.edit().putLong("since", System.currentTimeMillis()).apply(); setStatus("RECORDING")
        }
        stage = "floating controls"
        showPanel()
        stage = "running"
        main.post(tick)
    }

    /**
     * The library initialises OpenGL on its own thread but only waits briefly for it. On a slow
     * start it then reads a surface that does not exist yet (NullPointerException in
     * getSurfaceTexture). So start it here and wait until it is really ready.
     */
    private fun startGpu(s: GenericStream) {
        val gl = s.getGlInterface()
        gl.start()
        val deadline = System.currentTimeMillis() + 8000
        while (!(gl.isRunning && runCatching { gl.surfaceTexture }.isSuccess)) {
            check(System.currentTimeMillis() < deadline) { "The GPU did not start. Try a lower stream quality." }
            Thread.sleep(40)
        }
    }

    /** Some phones refuse playback capture; probe it first so it can never break the stream. */
    @SuppressLint("MissingPermission")
    private fun gameAudioWorks(mp: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mp).addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME).build()
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val record = AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config).build()
            val good = record.state == AudioRecord.STATE_INITIALIZED
            record.release()
            good
        } catch (e: Exception) { CrashLog.save(this, "game audio", e); false }
    }

    private fun toggleRecord() {
        val s = stream ?: return
        try {
            if (s.isRecording) { s.stopRecord(); finishRecord() }
            else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
                val f = File(dir, "RESTREAM_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
                s.startRecord(f.absolutePath, object : RecordController.Listener {
                    override fun onStatusChange(status: RecordController.Status) {}
                })
                recordFile = f
                Toast.makeText(this, "Recording started", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) { CrashLog.save(this, "record", e); Toast.makeText(this, "Recording failed: ${e.message}", Toast.LENGTH_LONG).show() }
    }
    private fun finishRecord() {
        if (recordFile != null) Toast.makeText(this, "Saved in My Videos", Toast.LENGTH_SHORT).show()
        recordFile = null
    }

    // ---------------- compact floating control bar ----------------
    private val INK = Color.parseColor("#F0141924")
    private val LINE = Color.parseColor("#2A3140")
    private val ACC = Color.parseColor("#7C6CF2")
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
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(6) }
    }
    private fun oval(c: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }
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
        signalIv = ImageView(this).apply { setImageResource(R.drawable.ic_signal); setColorFilter(GOOD) }
        head.addView(signalIv, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginStart = dp(12) })
        kbpsTv = TextView(this).apply { text = "0 kbps"; setTextColor(Color.WHITE); textSize = 14f }
        head.addView(kbpsTv, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(small(R.drawable.ic_minus) { collapse() })
        c.addView(head)

        val pages = listOf(buildMixerPage(), buildLayoutPage())
        val box = FrameLayout(this).apply { visibility = View.GONE }
        pages.forEach { it.visibility = View.GONE; box.addView(it) }
        contentBox = box
        fun openPage(i: Int) {
            if (currentPage == i) { currentPage = -1; box.visibility = View.GONE; return }
            currentPage = i
            box.visibility = View.VISIBLE
            pages.forEachIndexed { k, p -> p.visibility = if (k == i) View.VISIBLE else View.GONE }
            pages[i].alpha = 0f; pages[i].animate().alpha(1f).setDuration(160).start()
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val grey = Color.parseColor("#2C3444")
        actions.addView(circle(R.drawable.ic_mic, grey) { v ->
            micMuted = !micMuted
            val m = mix
            if (m != null) m.micGain = if (micMuted) 0f else micGainSaved
            else (stream?.audioSource as? MicrophoneSource)?.let { if (micMuted) it.mute() else it.unMute() }
            v.setImageResource(if (micMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            v.alpha = if (micMuted) 0.6f else 1f })
        actions.addView(circle(R.drawable.ic_eye, grey) { v ->
            Scene.hideScreen = !Scene.hideScreen; Scene.onChange?.invoke(); v.alpha = if (Scene.hideScreen) 0.45f else 1f
            Toast.makeText(this, if (Scene.hideScreen) "Screen hidden from viewers" else "Screen visible", Toast.LENGTH_SHORT).show() })
        actions.addView(circle(R.drawable.ic_play, grey) { v -> toggleRecord(); v.background = oval(if (recordFile != null) ACC else grey) })
        actions.addView(circle(R.drawable.ic_tune, grey) { openPage(0) })
        actions.addView(circle(R.drawable.ic_layers, grey) { openPage(1) })
        actions.addView(circle(R.drawable.ic_stop, Color.parseColor("#E5484D")) { v ->
            if (!stopArmed) { stopArmed = true; v.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start()
                Toast.makeText(this, "Tap again to stop", Toast.LENGTH_SHORT).show()
                main.postDelayed({ stopArmed = false; v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }, 3000) }
            else stopAll()
        })
        c.addView(actions, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        c.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        card = c

        root.addView(b); root.addView(c, LinearLayout.LayoutParams(dp(322), -2).apply { topMargin = dp(6) })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(-2, -2, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; x = dp(10); y = dp(40) }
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

    private fun buildLayoutPage(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        Scene.presets.forEachIndexed { i, name ->
            addView(TextView(context).apply {
                text = name; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD); background = roundBg(LINE, 12); setPadding(0, dp(11), 0, dp(11))
                setOnClickListener { val list = Scene.load(this@StreamService); Scene.preset(list, i); Scene.save(this@StreamService, list) }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
    }

    // ---------------- stats / health ----------------
    private val tick = object : Runnable {
        override fun run() {
            if (stopping) return
            val since = prefs.getLong("since", 0L)
            val live = prefs.getString("status", "").let { it == "LIVE" || it == "RECORDING" }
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
        val n = b.setContentTitle("RESTREAM is running").setContentText("Controls opens the floating bar")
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
        started = false; running = false
        try { stream?.let { if (it.isRecording) { it.stopRecord(); finishRecord() } } } catch (_: Exception) {}
        try { stream?.let { if (it.isStreaming) it.stopStream() } } catch (_: Exception) {}
        try { stream?.release() } catch (_: Exception) {}
        stream = null; mix = null; adapter = null
        Scene.hideScreen = false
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
        main.post { setStatus("Error: $reason"); stopAll() }
    }
    override fun onNewBitrate(bitrate: Long) {
        prefs.edit().putLong("bitrate", bitrate).apply()
        if (abr) try { adapter?.adaptBitrate(bitrate, stream?.getStreamClient()?.hasCongestion() ?: false) } catch (_: Exception) {}
    }
    override fun onDisconnect() { if (!stopping) setStatus("Offline") }
    override fun onAuthError() { main.post { setStatus("Error: stream key rejected"); stopAll() } }
    override fun onAuthSuccess() {}

    companion object {
        const val ACTION_STOP = "com.restream.app.STOP"
        @Volatile var running = false
        const val ACTION_PANEL = "com.restream.app.PANEL"
    }
}
