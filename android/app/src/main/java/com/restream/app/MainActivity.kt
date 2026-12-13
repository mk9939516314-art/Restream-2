package com.restream.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import java.io.File
import kotlin.concurrent.thread

/** Home: Stream now, Studio and My videos. */
class MainActivity : CaptureActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var body: FrameLayout
    private lateinit var nav: LinearLayout
    private var status: TextView? = null
    private var tab = 0
    private fun dp(n: Int) = Ui.dp(this, n)

    private val poll = object : Runnable {
        override fun run() {
            val raw = Quality.prefs(this@MainActivity).getString("status", "Offline") ?: "Offline"
            val s = if (!StreamService.running && !raw.startsWith("Error")) "Offline" else raw
            status?.let {
                it.text = if (s == "LIVE" || s == "RECORDING") "● $s  ${Quality.prefs(this@MainActivity).getString("info", "")}" else s
                it.setTextColor(if (s == "LIVE" || s == "RECORDING") Ui.GOOD else if (s.startsWith("Error")) Ui.DANGER else Ui.MUTED)
                it.visibility = if (s == "Offline") View.GONE else View.VISIBLE
            }
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = Ui.column(this)
        body = FrameLayout(this)
        nav = Ui.line(this).apply { background = Ui.round(this@MainActivity, Ui.SHEET, 0); setPadding(0, dp(8), 0, dp(8)) }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(nav)
        Ui.page(this, root)
        tab = intent.getIntExtra("tab", 0)
    }

    override fun onResume() { super.onResume(); show(tab); ui.post(poll) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(poll) }

    private fun show(i: Int) {
        tab = i; status = null
        nav.removeAllViews()
        listOf(R.drawable.ic_live to "Stream now", R.drawable.ic_layers to "Studio", R.drawable.ic_play to "My videos").forEachIndexed { k, (icon, label) ->
            val color = if (k == i) Ui.ACC else Ui.MUTED
            nav.addView(Ui.column(this).apply {
                gravity = Gravity.CENTER
                addView(Ui.icon(context, icon, 28, 2, tint = color), LinearLayout.LayoutParams(dp(28), dp(28)))
                addView(Ui.text(context, label, 12f, color, k == i).apply { gravity = Gravity.CENTER })
                setOnClickListener { if (k == 1) startActivity(Intent(context, StudioActivity::class.java)) else show(k) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val col = Ui.column(this).apply { setPadding(dp(18), dp(14), dp(18), dp(24)) }
        val head = Ui.line(this)
        head.addView(Ui.text(this, if (i == 2) "My videos" else "RESTREAM", 24f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(Ui.icon(this, R.drawable.ic_gear, 44, 11, Ui.CARD) { settings() })
        col.addView(head)
        if (i == 2) videos(col) else home(col)
        body.removeAllViews()
        body.addView(ScrollView(this).apply { addView(col); isFillViewport = true })
    }

    private fun home(col: LinearLayout) {
        status = Ui.text(this, "", 13f, Ui.MUTED, true).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        col.addView(status, Ui.lp(this, 14))
        val hero = Ui.card(this).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(28), dp(20), dp(20)) }
        hero.addView(Ui.icon(this, R.drawable.ic_live, 78, 20, Ui.ACC))
        hero.addView(Ui.text(this, "Stream like a pro", 22f, bold = true).apply { gravity = Gravity.CENTER }, Ui.lp(this, 16))
        hero.addView(Ui.text(this, "Games, apps and overlays, straight from your phone", 13f, Ui.MUTED).apply { gravity = Gravity.CENTER }, Ui.lp(this, 6))
        hero.addView(Ui.button(this, "▶  Set up stream") { startActivity(Intent(this, SetupActivity::class.java)) }, Ui.lp(this, 20))
        hero.addView(Ui.button(this, "Facing audio issues?  Fix here", Ui.ROW) { audio() }.apply { textSize = 13f }, Ui.lp(this, 12))
        col.addView(hero, Ui.lp(this, 18))
        col.addView(Ui.text(this, "OR", 12f, Ui.MUTED, true).apply { gravity = Gravity.CENTER }, Ui.lp(this, 18))
        col.addView(Ui.row(this, R.drawable.ic_play, "Without going live", "Record video") { startCapture(true) }, Ui.lp(this, 18))
        if (StreamService.running) {
            col.addView(Ui.button(this, "Show floating controls", Ui.ROW) { startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_PANEL)) }, Ui.lp(this, 12))
            col.addView(Ui.button(this, "Stop", Ui.DANGER) {
                startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP)); ui.postDelayed({ show(tab) }, 600) }, Ui.lp(this, 10))
        }
        if (CrashLog.last(this).isNotEmpty())
            col.addView(Ui.row(this, R.drawable.ic_tune, "Something failed", "View error report") { report() }, Ui.lp(this, 12))
    }

    private fun report() {
        val text = CrashLog.last(this)
        val box = Ui.column(this)
        box.addView(Ui.button(this, "Copy report") {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("RESTREAM error", text))
            toast("Copied. Paste it in chat.") })
        box.addView(Ui.text(this, text, 11f, Ui.MUTED).apply { setTextIsSelectable(true) }, Ui.lp(this, 12))
        Ui.sheet(this, "Error report", box).show()
    }

    private fun audio() {
        val p = Quality.prefs(this)
        Ui.choose(this, "Audio source (try Mic only if sound breaks)", Quality.audios.map { it.first },
            Quality.audios.indexOfFirst { it.second == p.getString("audio", "mix") }) { p.edit().putString("audio", Quality.audios[it].second).apply() }
    }

    private fun settings() {
        val box = Ui.column(this)
        val d = Ui.sheet(this, "Settings", box)
        if (Session.loggedIn(this)) box.addView(Ui.button(this, "Log out", Ui.ROW) {
            Session.logout(this); Vault.forget(this); Quality.prefs(this).edit().remove("destId").apply(); d.dismiss(); toast("Logged out") })
        if (CrashLog.last(this).isNotEmpty()) box.addView(Ui.button(this, "View last error", Ui.ROW) { d.dismiss(); report() }, Ui.lp(this, 10))
        val v = packageManager.getPackageInfo(packageName, 0).versionName
        box.addView(Ui.text(this, "Version $v", 12f, Ui.MUTED).apply { gravity = Gravity.CENTER }, Ui.lp(this, 14))
        d.show()
    }

    // ---------------- recordings ----------------
    private fun recordings(): List<File> = (getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir)
        .listFiles { f -> f.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun videos(col: LinearLayout) {
        val files = recordings()
        if (files.isEmpty()) col.addView(Ui.text(this, "Nothing here yet. Record a video from Stream now, or tap record in the floating controls.", 14f, Ui.MUTED), Ui.lp(this, 20))
        files.forEach { f ->
            val card = Ui.line(this).apply { background = Ui.ripple(Ui.round(context, Ui.CARD, 16, Ui.LINE)); setPadding(dp(10), dp(10), dp(10), dp(10)) }
            val thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.BLACK) }
            card.addView(thumb, LinearLayout.LayoutParams(dp(72), dp(72)))
            thread {
                @Suppress("DEPRECATION")
                val bmp = ThumbnailUtils.createVideoThumbnail(f.absolutePath, MediaStore.Images.Thumbnails.MINI_KIND)
                runOnUiThread { thumb.setImageBitmap(bmp) }
            }
            card.addView(Ui.column(this).apply {
                addView(Ui.text(context, f.name.removePrefix("RESTREAM_").removeSuffix(".mp4"), 14f, bold = true))
                addView(Ui.text(context, "%.1f MB".format(f.length() / 1048576f), 12f, Ui.MUTED))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            card.setOnClickListener { videoMenu(f) }
            col.addView(card, Ui.lp(this, 12))
        }
    }

    private fun videoMenu(f: File) {
        val items = mutableListOf("Play", "Delete")
        if (Build.VERSION.SDK_INT >= 29) items.add(1, "Save to Gallery")
        Ui.choose(this, "Video", items, -1) { i ->
            when (items[i]) {
                "Play" -> startActivity(Intent(this, PlayerActivity::class.java).putExtra("path", f.absolutePath))
                "Save to Gallery" -> export(f)
                else -> { f.delete(); show(2) }
            }
        }
    }

    private fun export(f: File) {
        if (Build.VERSION.SDK_INT < 29) return
        thread {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, f.name); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/RESTREAM")
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                toast("Saved to Gallery")
            } catch (e: Exception) { toast(e.message ?: "Could not save") }
        }
    }
}
