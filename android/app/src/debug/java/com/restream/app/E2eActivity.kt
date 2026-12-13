package com.restream.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** Debug builds only: starts a real stream to a test RTMP server so CI can verify the pipeline. */
class E2eActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        startActivityForResult((getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent(), 1)
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res == RESULT_OK && data != null) {
            val i = Intent(this, StreamService::class.java).putExtra("code", res).putExtra("data", data)
                .putExtra("url", intent.getStringExtra("url")).putExtra("long", intent.getIntExtra("long", 1280))
                .putExtra("fps", intent.getIntExtra("fps", 30)).putExtra("bitrate", 3_000_000)
                .putExtra("aspect", "9:16").putExtra("audio", "mix")
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        }
        finish()
    }
}
