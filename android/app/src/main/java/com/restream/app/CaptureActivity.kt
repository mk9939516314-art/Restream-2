package com.restream.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import kotlin.concurrent.thread

/** Base for screens that can start a capture: permissions, then screen consent, then the service. */
abstract class CaptureActivity : Activity() {
    private var record = false
    fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    fun startCapture(recordOnly: Boolean) {
        record = recordOnly
        if (StreamService.running) { toast("Already running. Use the floating controls to stop."); return }
        if (!recordOnly && (!Session.loggedIn(this) || Quality.prefs(this).getString("destId", null) == null)) {
            toast("Pick where to stream first"); startActivity(Intent(this, SetupActivity::class.java)); return
        }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !Quality.prefs(this).getBoolean("askedNotif", false)) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) { Quality.prefs(this).edit().putBoolean("askedNotif", true).apply(); requestPermissions(need.toTypedArray(), 2); return }
        if (!Settings.canDrawOverlays(this) && !Quality.prefs(this).getBoolean("askedOverlay", false)) {
            Quality.prefs(this).edit().putBoolean("askedOverlay", true).apply()
            toast("Allow 'Display over other apps' for floating controls, then tap again")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); return
        }
        startActivityForResult((getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent(), REQ)
    }

    override fun onRequestPermissionsResult(r: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(r, p, g)
        if (r != 2) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCapture(record)
        else toast("Microphone permission is required")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ || res != RESULT_OK || data == null) return
        if (record) { Quality.start(this, res, data, null); moveTaskToBack(true); return }
        val id = Quality.prefs(this).getString("destId", "") ?: ""
        toast("Connecting… (server may take up to a minute to wake)")
        thread {
            try {
                val url = Session.call(this) { Api.ingestUrl(Session.API, it, id) }
                runOnUiThread {
                    // Android only lets a visible app start the capture service.
                    try { Quality.start(this, res, data, url); moveTaskToBack(true) }
                    catch (e: Exception) { CrashLog.save(this, "start service", e); toast("Keep RESTREAM open while connecting, then try again") }
                }
            } catch (e: Exception) { CrashLog.save(this, "server", e); toast(e.message ?: "Network error") }
        }
    }

    companion object { private const val REQ = 100 }
}
