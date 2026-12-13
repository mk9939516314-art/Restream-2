package com.restream.app

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.concurrent.thread

/** Stream settings: quality, orientation, audio and destination, then on to the preview. */
class SetupActivity : CaptureActivity() {
    private lateinit var col: LinearLayout
    private var dests: List<Api.Dest>? = null
    private var error: String? = null
    private var busy = false
    private fun dp(n: Int) = Ui.dp(this, n)
    private val prefs by lazy { Quality.prefs(this) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        col = Ui.column(this).apply { setPadding(dp(18), dp(12), dp(18), dp(24)) }
        Ui.page(this, ScrollView(this).apply { addView(col); isFillViewport = true })
        build()
        if (Session.loggedIn(this)) load()
    }

    private fun load() {
        error = null
        thread {
            try { val list = Session.call(this) { Api.destinations(Session.API, it) }; runOnUiThread { dests = list; build() } }
            catch (e: Exception) { runOnUiThread { error = e.message ?: "Network error"; build() } }
        }
    }

    private fun choice(title: String, values: List<String>, selected: Int, onPick: (Int) -> Unit) =
        Ui.choose(this, title, values, selected) { onPick(it); build() }

    private fun build() {
        col.removeAllViews()
        col.addView(Ui.line(this).apply {
            addView(Ui.icon(context, R.drawable.ic_back, 44, 11, Ui.CARD) { finish() })
            addView(Ui.text(context, "Stream settings", 20f, bold = true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(14) })
        })
        val res = Quality.res(this); val fps = Quality.fps(this); val kbps = Quality.kbps(this)
        col.addView(Ui.row(this, R.drawable.ic_gear, "Stream quality  •  needs ${"%.1f".format(kbps / 1000f * 1.25f)} Mbps upload", "${Quality.name(this)}  $fps fps") {
            val options = Quality.resolutions.flatMap { r -> listOf(30, 60).map { f -> Triple("${r.first}  $f fps", r.second, f) } }
            choice("Stream quality", options.map { it.first }, options.indexOfFirst { it.second == res && it.third == fps }) { i ->
                prefs.edit().putInt("res", options[i].second).putInt("fps", options[i].third).putInt("kbps", Quality.recommended(options[i].second, options[i].third)).apply() }
        }, Ui.lp(this, 18))

        val aspect = Quality.aspect(this)
        val mode = Ui.line(this).apply { background = Ui.round(context, Ui.CARD, 16, Ui.LINE); setPadding(dp(16), dp(12), dp(12), dp(12)) }
        mode.addView(Ui.column(this).apply {
            addView(Ui.text(context, "Stream mode", 13f, Ui.MUTED))
            addView(Ui.text(context, when (aspect) { "16:9" -> "Landscape"; "9:16" -> "Portrait"; else -> aspect }, 16f, bold = true))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        listOf("16:9" to "▭", "9:16" to "▯").forEach { (value, glyph) ->
            mode.addView(Ui.button(this, glyph, if (aspect == value) Ui.ACC else Ui.ROW) { prefs.edit().putString("aspect", value).apply(); build() },
                LinearLayout.LayoutParams(dp(58), -2).apply { marginStart = dp(8) })
        }
        col.addView(mode, Ui.lp(this, 10))

        val audio = prefs.getString("audio", "mix")
        col.addView(Ui.row(this, R.drawable.ic_mic, "Audio", Quality.audios.firstOrNull { it.second == audio }?.first ?: "Mic + game sound") {
            choice("Audio", Quality.audios.map { it.first }, Quality.audios.indexOfFirst { it.second == audio }) { prefs.edit().putString("audio", Quality.audios[it].second).apply() }
        }, Ui.lp(this, 10))
        col.addView(Ui.row(this, R.drawable.ic_tune, "Advanced", "$kbps kbps • ${if (prefs.getBoolean("abr", true)) "Adaptive" else "Fixed"} • ${prefs.getInt("kf", 2)}s keyframe") { advanced() }, Ui.lp(this, 10))

        col.addView(Ui.text(this, "Stream on", 16f, bold = true), Ui.lp(this, 22))
        if (!Session.loggedIn(this)) { login(); return }
        val list = dests
        when {
            error != null -> { col.addView(Ui.text(this, error!!, 13f, Ui.DANGER), Ui.lp(this, 10)); col.addView(Ui.button(this, "Retry", Ui.ROW) { load(); build() }, Ui.lp(this, 10))
                col.addView(Ui.button(this, "Log in again", Ui.ROW) { Session.logout(this); error = null; build() }, Ui.lp(this, 10)) }
            list == null -> col.addView(Ui.text(this, "Loading… the server can take a minute to wake up.", 13f, Ui.MUTED), Ui.lp(this, 10))
            else -> {
                if (list.none { it.id == prefs.getString("destId", null) }) {
                    if (list.isEmpty()) prefs.edit().remove("destId").apply() else prefs.edit().putString("destId", list[0].id).apply()
                }
                list.forEach { d ->
                    val on = d.id == prefs.getString("destId", null)
                    col.addView(Ui.line(this).apply {
                        background = Ui.ripple(Ui.round(context, Ui.CARD, 16, if (on) Ui.ACC else Ui.LINE)); setPadding(dp(16), dp(14), dp(16), dp(14))
                        addView(Ui.column(context).apply {
                            addView(Ui.text(context, d.name, 16f, bold = true)); addView(Ui.text(context, d.url, 11f, Ui.MUTED))
                        }, LinearLayout.LayoutParams(0, -2, 1f))
                        addView(Ui.text(context, if (on) "●" else "○", 22f, if (on) Ui.ACC else Ui.MUTED))
                        setOnClickListener { prefs.edit().putString("destId", d.id).apply(); build() }
                    }, Ui.lp(this, 10))
                }
                col.addView(Ui.button(this, "+  Add destination", Ui.ROW) { addSheet() }, Ui.lp(this, 10))
            }
        }
        col.addView(Ui.button(this, "Next: Stream preview  →") {
            if (prefs.getString("destId", null) == null) toast("Add a destination first")
            else startActivity(Intent(this, StudioActivity::class.java).putExtra("golive", true))
        }, Ui.lp(this, 24))
    }

    private fun advanced() {
        val items = listOf("Bitrate", "Bitrate mode", "Keyframe interval")
        Ui.choose(this, "Advanced", items, -1) { which ->
            when (which) {
                0 -> choice("Bitrate", Quality.bitrates.map { "$it kbps" }, Quality.bitrates.indexOf(Quality.kbps(this))) { prefs.edit().putInt("kbps", Quality.bitrates[it]).apply() }
                1 -> choice("Bitrate mode", listOf("Adaptive (follows your network)", "Fixed"), if (prefs.getBoolean("abr", true)) 0 else 1) { prefs.edit().putBoolean("abr", it == 0).apply() }
                else -> choice("Keyframe interval", listOf("1 s", "2 s (recommended)", "3 s", "4 s"), prefs.getInt("kf", 2) - 1) { prefs.edit().putInt("kf", it + 1).apply() }
            }
        }
    }

    private fun login() {
        val box = Ui.card(this)
        val email = Ui.field(this, "Email").apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS; setText(Vault.email(context)) }
        val pass = Ui.field(this, "Password (min 10 characters)").apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(Vault.password(context)) }
        fun sign(kind: String) {
            val em = email.text.toString().trim(); val pw = pass.text.toString()
            if (kind == "register" && pw.length < 10) { toast("Password must be at least 10 characters"); return }
            if (busy) return
            busy = true; toast("Please wait… the server can take a minute to wake up")
            thread {
                try { Session.sign(this, kind, em, pw); runOnUiThread { busy = false; build(); load() } }
                catch (e: Exception) { busy = false; toast(e.message ?: "Network error") }
            }
        }
        box.addView(Ui.text(this, "Sign in to save your stream keys", 14f, Ui.MUTED))
        box.addView(email, Ui.lp(this, 12)); box.addView(pass, Ui.lp(this, 8))
        box.addView(Ui.button(this, "Log in") { sign("login") }, Ui.lp(this, 14))
        box.addView(Ui.button(this, "Create account", Ui.ROW) { sign("register") }, Ui.lp(this, 8))
        col.addView(box, Ui.lp(this, 10))
    }

    private fun addSheet() {
        val presets = listOf(Triple("YouTube", "rtmp://a.rtmp.youtube.com/live2", "youtube"), Triple("Twitch", "rtmp://live.twitch.tv/app", "twitch"),
            Triple("Facebook", "rtmps://live-api-s.facebook.com:443/rtmp/", "facebook"), Triple("Custom", "", "custom_rtmp"))
        var platform = "youtube"
        val box = Ui.column(this)
        val name = Ui.field(this, "Name").apply { setText("YouTube") }
        val url = Ui.field(this, "RTMP URL").apply { setText(presets[0].second) }
        val key = Ui.field(this, "Stream key").apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val chips = Ui.line(this)
        val views = presets.map { p -> Ui.text(this, p.first, 13f, bold = true).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12)) } }
        fun pick(i: Int) { platform = presets[i].third; views.forEachIndexed { k, v -> v.background = Ui.round(this, if (k == i) Ui.ACC else Ui.ROW, 12) } }
        views.forEachIndexed { i, v ->
            v.setOnClickListener { pick(i); name.setText(presets[i].first); url.setText(presets[i].second) }
            chips.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(6) })
        }
        pick(0)
        lateinit var d: Dialog
        box.addView(chips); box.addView(name, Ui.lp(this, 10)); box.addView(url, Ui.lp(this, 8)); box.addView(key, Ui.lp(this, 8))
        box.addView(Ui.button(this, "Save destination") {
            thread {
                try {
                    Session.call(this) { Api.addDestination(Session.API, it, platform, name.text.toString(), url.text.toString().trim(), key.text.toString().trim()) }
                    runOnUiThread { d.dismiss(); load() }
                } catch (e: Exception) { toast(e.message ?: "Error") }
            }
        }, Ui.lp(this, 14))
        d = Ui.sheet(this, "Add destination", box); d.show()
    }
}
