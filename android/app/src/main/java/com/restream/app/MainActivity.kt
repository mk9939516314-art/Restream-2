package com.restream.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.*
import kotlin.concurrent.thread

/** Premium single-activity UI built without UI libraries: fast start, small APK. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("rs", Context.MODE_PRIVATE) }
    private var dests: List<Api.Dest> = emptyList()
    private var platform = "custom_rtmp"
    private val API = "https://restream-api-9rl8.onrender.com"

    private val BG = Color.parseColor("#0B0D12")
    private val PANEL = Color.parseColor("#141821")
    private val LINE = Color.parseColor("#252B38")
    private val ACC = Color.parseColor("#FF5A36")
    private val MUTED = Color.parseColor("#8B95A7")
    private val GREEN = Color.parseColor("#2ECC71")

    private lateinit var email: EditText
    private lateinit var pass: EditText
    private lateinit var authBox: LinearLayout
    private lateinit var appBox: LinearLayout
    private lateinit var pages: List<LinearLayout>
    private lateinit var tabs: List<TextView>
    private lateinit var spinner: Spinner
    private lateinit var settingsBox: LinearLayout
    private lateinit var status: TextView
    private lateinit var dot: View
    private lateinit var info: TextView
    private lateinit var destList: LinearLayout

    private val resolutions = listOf("480p" to 854, "720p" to 1280, "1080p" to 1920, "1440p" to 2560, "4K" to 3840)
    private val bitrates = listOf(1000, 1500, 2500, 3500, 4500, 6000, 9000, 12000, 16000, 20000, 30000)
    private val aspects = listOf("9:16", "16:9", "1:1", "4:5")
    private fun recommended(res: Int, fps: Int): Int {
        val base = when { res >= 3840 -> 20000; res >= 2560 -> 12000; res >= 1920 -> 6000; res >= 1280 -> 3000; else -> 1200 }
        return if (fps >= 60) (base * 3 / 2) else base
    }
    private val audios = listOf("Mic + game sound" to "mix", "Game sound only" to "game", "Mic only" to "mic", "Silent" to "off")

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun rounded(c: Int, r: Int = 14, stroke: Int = 0) = GradientDrawable().apply {
        setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun toast(m: String) = ui.post { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }
    private fun token() = prefs.getString("token", null)

    private fun View.press(): View { setOnTouchListener { v, e ->
        when (e.action) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }
        false }; return this }
    private fun label(t: String) = TextView(this).apply { text = t.uppercase(); textSize = 11f; setTextColor(MUTED); letterSpacing = 0.1f; setTypeface(typeface, Typeface.BOLD) }
    private fun card() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(PANEL, 18, LINE); setPadding(dp(16), dp(14), dp(16), dp(16)) }
    private fun et(hint: String, pw: Boolean = false) = EditText(this).apply {
        this.hint = hint; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(MUTED); textSize = 15f
        background = rounded(BG, 12, LINE); setPadding(dp(14), dp(13), dp(14), dp(13))
        if (pw) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
    private fun btn(t: String, color: Int = ACC, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
        background = rounded(color, 14); stateListAnimator = null; setOnClickListener { f() }; press() }
    private fun spin(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items); setSelection(sel.coerceIn(0, items.size - 1)) }

    private val poll = object : Runnable {
        override fun run() {
            val s = prefs.getString("status", "Offline") ?: "Offline"
            val kbps = prefs.getLong("bitrate", 0) / 1000
            val sec = ((System.currentTimeMillis() - prefs.getLong("since", System.currentTimeMillis())) / 1000).coerceAtLeast(0)
            when {
                s == "LIVE" -> { status.text = String.format("LIVE  %02d:%02d  •  %d kbps", sec / 60, sec % 60, kbps); status.setTextColor(GREEN); dot.background = rounded(GREEN, 6) }
                s.startsWith("Error") -> { status.text = s; status.setTextColor(ACC); dot.background = rounded(ACC, 6) }
                else -> { status.text = s; status.setTextColor(MUTED); dot.background = rounded(MUTED, 6) }
            }
            info.text = if (s == "LIVE") (prefs.getString("info", "") ?: "") else info.text
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = BG; window.navigationBarColor = BG
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG); setPadding(dp(18), dp(40), dp(18), dp(30)) }
        root.setOnApplyWindowInsetsListener { v, ins ->
            val t = if (Build.VERSION.SDK_INT >= 30) ins.getInsets(WindowInsets.Type.systemBars()).top else 0
            val bt = if (Build.VERSION.SDK_INT >= 30) ins.getInsets(WindowInsets.Type.systemBars()).bottom else 0
            v.setPadding(dp(18), dp(24) + t, dp(18), dp(30) + bt); ins }

        val title = SpannableString("RESTREAM").apply { setSpan(ForegroundColorSpan(ACC), 2, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        root.addView(TextView(this).apply { text = title; textSize = 26f; setTextColor(Color.WHITE); letterSpacing = 0.16f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER })
        val pill = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; background = rounded(PANEL, 22, LINE); setPadding(dp(16), dp(10), dp(16), dp(10)) }
        dot = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) }; background = rounded(MUTED, 6) }
        ValueAnimator.ofFloat(1f, 0.3f).apply { duration = 1000; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; addUpdateListener { dot.alpha = it.animatedValue as Float }; start() }
        status = TextView(this).apply { text = "Offline"; textSize = 14f; setTextColor(MUTED); setTypeface(typeface, Typeface.BOLD) }
        pill.addView(dot); pill.addView(status)
        root.addView(pill, lp(14))
        info = TextView(this).apply { textSize = 12f; setTextColor(MUTED); gravity = Gravity.CENTER }
        root.addView(info, lp(6))

        // ---------- sign in ----------
        authBox = card()
        authBox.addView(label("Welcome back"))
        email = et("Email").apply { setText(Vault.email(this@MainActivity)); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            if (Build.VERSION.SDK_INT >= 26) setAutofillHints(View.AUTOFILL_HINT_USERNAME) }
        pass = et("Password (min 10 characters)", true).apply { setText(Vault.password(this@MainActivity))
            if (Build.VERSION.SDK_INT >= 26) setAutofillHints(View.AUTOFILL_HINT_PASSWORD) }
        authBox.addView(email, lp(10)); authBox.addView(pass, lp(8))
        authBox.addView(btn("Log in") { doAuth("login") }, lp(14))
        authBox.addView(btn("Create account", LINE) { doAuth("register") }, lp(8))
        authBox.addView(TextView(this).apply { text = "Your login is saved securely on this phone, so you only sign in once."; textSize = 11f; setTextColor(MUTED); gravity = Gravity.CENTER }, lp(10))
        root.addView(authBox, lp(18))

        // ---------- app ----------
        appBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(PANEL, 16, LINE); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        val names = listOf("LIVE", "DESTINATIONS", "STUDIO")
        tabs = names.map { n -> TextView(this).apply { text = n; textSize = 11f; gravity = Gravity.CENTER; letterSpacing = 0.08f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(11), 0, dp(11)) } }
        tabs.forEachIndexed { i, t -> seg.addView(t, LinearLayout.LayoutParams(0, -2, 1f)); t.setOnClickListener { selectTab(i) } }
        appBox.addView(seg)

        // LIVE page
        val live = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c1 = card()
        c1.addView(label("Stream to"))
        spinner = Spinner(this); c1.addView(spinner, lp(4))
        c1.addView(label("Stream quality"), lp(14))
        settingsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c1.addView(settingsBox, lp(2))
        buildSettings()
        live.addView(c1, lp(12))
        live.addView(btn("●   GO LIVE") { goLive() }.apply { minHeight = dp(58); textSize = 17f }, lp(14))
        live.addView(btn("Stop", LINE) { startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP)) }, lp(8))
        live.addView(btn("Show floating controls", LINE) { startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_PANEL)) }, lp(8))

        // DESTINATIONS page
        val dpage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c2 = card(); c2.addView(label("Your destinations")); destList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; c2.addView(destList, lp(8))
        dpage.addView(c2, lp(12))
        val c3 = card(); c3.addView(label("Add destination"))
        val dn = et("Name (e.g. My YouTube)"); val du = et("RTMP URL"); val dk = et("Stream key", true)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun preset(n: String, u: String, p: String) = btn(n, LINE) { dn.setText(n); du.setText(u); platform = p }.apply { textSize = 12f }
        listOf(preset("Twitch", "rtmp://live.twitch.tv/app", "twitch"), preset("YouTube", "rtmp://a.rtmp.youtube.com/live2", "youtube"),
            preset("Facebook", "rtmps://live-api-s.facebook.com:443/rtmp/", "facebook"), preset("Custom", "", "custom_rtmp"))
            .forEachIndexed { i, v -> row.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(5) }) }
        c3.addView(row, lp(10)); c3.addView(dn, lp(8)); c3.addView(du, lp(8)); c3.addView(dk, lp(8))
        c3.addView(btn("Save destination") {
            thread { try { authed { Api.addDestination(API, it, platform, dn.text.toString(), du.text.toString(), dk.text.toString()) }
                ui.post { dn.setText(""); du.setText(""); dk.setText("") }; toast("Saved"); loadDests() } catch (e: Exception) { toast(e.message ?: "Error") } }
        }, lp(12))
        dpage.addView(c3, lp(14))

        // STUDIO page
        val studio = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c4 = card(); c4.addView(label("Studio"))
        c4.addView(TextView(this).apply { text = "Place and resize your screen capture, add text, links, subscriber badges, QR codes and pictures on a live canvas. Edit while streaming."; setTextColor(MUTED); textSize = 13f }, lp(6))
        c4.addView(btn("Open studio") { startActivity(Intent(this, StudioActivity::class.java)) }, lp(12))
        studio.addView(c4, lp(12))
        val c5 = card(); c5.addView(label("Account"))
        c5.addView(btn("Log out", LINE) { prefs.edit().remove("token").remove("refresh").apply(); showState() }, lp(10))
        c5.addView(btn("Forget saved login", LINE) { Vault.forget(this); email.setText(""); pass.setText(""); toast("Saved login removed") }, lp(8))
        studio.addView(c5, lp(14))

        pages = listOf(live, dpage, studio)
        pages.forEach { appBox.addView(it) }
        root.addView(appBox)
        setContentView(ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true; addView(root) })

        selectTab(0, false)
        showState()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        // gentle entrance
        root.alpha = 0f; root.translationY = dp(14).toFloat(); root.animate().alpha(1f).translationY(0f).setDuration(380).start()
    }

    private fun buildSettings() {
        settingsBox.removeAllViews()
        val res = prefs.getInt("res", 1920); val fps = prefs.getInt("fps", 30)
        val kbps = prefs.getInt("kbps", recommended(res, fps)); val kf = prefs.getInt("kf", 2)
        val aspect = prefs.getString("aspect", "9:16") ?: "9:16"
        val audio = prefs.getString("audio", "mix") ?: "mix"
        val adaptive = prefs.getBoolean("abr", true)
        fun add(icon: Int, label: String, value: String, f: () -> Unit) = settingsBox.addView(Ui.row(this, icon, label, value, f))
        add(R.drawable.ic_expand, "Resolution", resolutions.firstOrNull { it.second == res }?.first ?: "1080p") {
            Ui.choose(this, "Resolution", resolutions.map { it.first }, resolutions.indexOfFirst { it.second == res }) { i ->
                prefs.edit().putInt("res", resolutions[i].second).putInt("kbps", recommended(resolutions[i].second, fps)).apply(); buildSettings() } }
        add(R.drawable.ic_gear, "Video quality", if (adaptive) "Adaptive" else "Fixed") {
            Ui.choose(this, "Video quality", listOf("Adaptive (adjusts to your network)", "Fixed (always full bitrate)"), if (adaptive) 0 else 1) { i ->
                prefs.edit().putBoolean("abr", i == 0).apply(); buildSettings() } }
        add(R.drawable.ic_signal, "Bitrate", "Max $kbps kbps") {
            Ui.choose(this, "Bitrate (kbps)", bitrates.map { "$it kbps" }, bitrates.indexOf(kbps)) { i -> prefs.edit().putInt("kbps", bitrates[i]).apply(); buildSettings() } }
        add(R.drawable.ic_play, "Frame rate", "$fps fps") {
            Ui.choose(this, "Frame rate", listOf("30 fps", "60 fps"), if (fps == 60) 1 else 0) { i ->
                val f = if (i == 1) 60 else 30
                prefs.edit().putInt("fps", f).putInt("kbps", recommended(res, f)).apply(); buildSettings() } }
        add(R.drawable.ic_layers, "Keyframe interval", "$kf s") {
            Ui.choose(this, "Keyframe interval", listOf("1 s", "2 s (recommended)", "3 s", "4 s"), kf - 1) { i -> prefs.edit().putInt("kf", i + 1).apply(); buildSettings() } }
        add(R.drawable.ic_rotate, "Video aspect ratio", aspect) {
            Ui.choose(this, "Video aspect ratio", listOf("9:16  •  Shorts / Reels / TikTok", "16:9  •  YouTube / Twitch", "1:1  •  Square", "4:5  •  Portrait feed"), aspects.indexOf(aspect)) { i ->
                prefs.edit().putString("aspect", aspects[i]).apply(); buildSettings() } }
        add(R.drawable.ic_mic, "Audio", audios.firstOrNull { it.second == audio }?.first ?: "Mic + game sound") {
            Ui.choose(this, "Audio", audios.map { it.first }, audios.indexOfFirst { it.second == audio }) { i -> prefs.edit().putString("audio", audios[i].second).apply(); buildSettings() } }
    }

    private fun selectTab(i: Int, animate: Boolean = true) {
        tabs.forEachIndexed { k, t -> t.setTextColor(if (k == i) Color.WHITE else MUTED); t.background = rounded(if (k == i) ACC else Color.TRANSPARENT, 12) }
        pages.forEachIndexed { k, p ->
            if (k == i) { p.visibility = View.VISIBLE; if (animate) { p.alpha = 0f; p.translationY = dp(10).toFloat(); p.animate().alpha(1f).translationY(0f).setDuration(220).start() } }
            else p.visibility = View.GONE
        }
    }

    override fun onResume() { super.onResume(); ui.post(poll) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(poll) }

    private fun showState() {
        val logged = token() != null
        authBox.visibility = if (logged) View.GONE else View.VISIBLE
        appBox.visibility = if (logged) View.VISIBLE else View.GONE
        if (logged) loadDests()
        else if (Vault.email(this).isNotEmpty() && Vault.password(this).isNotEmpty() && !autoTried) { autoTried = true; doAuth("login", silent = true) }
    }
    private var autoTried = false

    /** Run an API call; on an expired token refresh it, or silently sign in again with the saved login. */
    private fun <T> authed(f: (String) -> T): T {
        try { return f(token()!!) } catch (e: Api.ApiError) {
            val m = e.message ?: ""
            if (!m.contains("token", true)) throw e
            try {
                val rt = prefs.getString("refresh", null) ?: throw e
                val t = Api.refresh(API, rt)
                prefs.edit().putString("token", t.access).putString("refresh", t.refresh).apply()
                return f(t.access)
            } catch (_: Exception) {
                val em = Vault.email(this); val pw = Vault.password(this)
                if (em.isEmpty() || pw.isEmpty()) throw e
                val t = Api.auth(API, "login", em, pw)
                prefs.edit().putString("token", t.access).putString("refresh", t.refresh).apply()
                return f(t.access)
            }
        }
    }

    private fun doAuth(kind: String, silent: Boolean = false) {
        val em = email.text.toString().trim(); val pw = pass.text.toString()
        if (kind == "register" && pw.length < 10) { toast("Password must be at least 10 characters"); return }
        if (!silent) toast("Please wait… (the server may need ~50s to wake up)")
        info.text = if (silent) "Signing you in…" else info.text
        thread {
            try {
                val t = Api.auth(API, kind, if (silent) Vault.email(this) else em, if (silent) Vault.password(this) else pw)
                prefs.edit().putString("token", t.access).putString("refresh", t.refresh).apply()
                if (!silent) Vault.save(this, em, pw)
                ui.post { info.text = ""; showState() }
            } catch (e: Exception) { ui.post { info.text = "" }; if (!silent) toast(e.message ?: "Network error") }
        }
    }

    private fun loadDests() = thread {
        try {
            dests = authed { Api.destinations(API, it) }
            ui.post {
                spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, dests.map { it.name })
                destList.removeAllViews()
                if (dests.isEmpty()) destList.addView(TextView(this).apply { text = "Nothing yet. Add your first destination below."; setTextColor(MUTED); textSize = 13f })
                dests.forEach { d -> destList.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8))
                    addView(TextView(context).apply { text = d.name; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD) })
                    addView(TextView(context).apply { text = d.url; setTextColor(MUTED); textSize = 12f }) }) }
            }
        } catch (e: Exception) { toast(e.message ?: "Error") }
    }

    private fun goLive() {
        if (dests.isEmpty()) { toast("Add a destination first"); selectTab(1); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return }
        if (!Settings.canDrawOverlays(this) && !prefs.getBoolean("askedOverlay", false)) {
            prefs.edit().putBoolean("askedOverlay", true).apply()
            toast("Allow 'Display over other apps' for the floating controls, then tap GO LIVE again")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); return
        }
        startActivityForResult((getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent(), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 100 || res != RESULT_OK || data == null) return
        val d = dests[spinner.selectedItemPosition]
        val res = prefs.getInt("res", 1920); val fps = prefs.getInt("fps", 30)
        val kbps = prefs.getInt("kbps", recommended(res, fps)); val kf = prefs.getInt("kf", 2)
        val aspect = prefs.getString("aspect", "9:16") ?: "9:16"; val audio = prefs.getString("audio", "mix") ?: "mix"
        val abr = prefs.getBoolean("abr", true)
        thread {
            try {
                val url = authed { Api.ingestUrl(API, it, d.id) }
                val i = Intent(this, StreamService::class.java).putExtra("code", res).putExtra("data", data).putExtra("url", url)
                    .putExtra("long", res).putExtra("fps", fps).putExtra("bitrate", kbps * 1000)
                    .putExtra("aspect", aspect).putExtra("audio", audio).putExtra("abr", abr).putExtra("kf", kf)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                moveTaskToBack(true)
            } catch (e: Exception) { toast(e.message ?: "Error") }
        }
    }

    override fun onRequestPermissionsResult(r: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(r, p, g)
        if (r == 2 && g.firstOrNull() == PackageManager.PERMISSION_GRANTED) goLive()
        else if (r == 2) toast("Microphone permission is required")
    }
}
