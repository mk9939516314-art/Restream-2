package com.restream.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import java.io.File

/** Only in CI test builds (-Pe2e): seeds a layered scene, opens screens and starts real captures. */
class E2eActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val screen = intent.getStringExtra("screen")
        if (screen == "stop") { startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP)); finish(); return }
        if (screen != null) {
            Quality.prefs(this).edit().putString("token", "e2e").commit()
            val target = when (screen) { "setup" -> SetupActivity::class.java; "studio" -> StudioActivity::class.java; else -> MainActivity::class.java }
            startActivity(Intent(this, target).putExtra("golive", screen == "studio").putExtra("tab", if (screen == "videos") 2 else 0))
            finish(); return
        }
        val bg = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        Canvas(bg).apply { drawColor(Color.rgb(200, 40, 120)) }
        val f = File(filesDir, "bg.png"); f.outputStream().use { bg.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Scene.save(this, listOf(Layer(2, "image", label = "background", uri = Uri.fromFile(f).toString(), fit = "fill"),
            Layer.screen().apply { fit = "top" }, Layer(3, "text", "LAYER TEST", cx = 0.5f, cy = 0.8f, w = 0.6f, rot = 12f)))
        startActivityForResult((getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent(), 1)
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res == RESULT_OK && data != null) {
            Quality.prefs(this).edit().putInt("res", intent.getIntExtra("long", 1280)).putInt("fps", intent.getIntExtra("fps", 30)).commit()
            Quality.start(this, res, data, intent.getStringExtra("url"))
        }
        finish()
    }
}
