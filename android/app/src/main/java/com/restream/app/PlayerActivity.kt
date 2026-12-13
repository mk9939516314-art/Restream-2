package com.restream.app

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView

class PlayerActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val video = VideoView(this)
        val root = FrameLayout(this).apply { addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
        Ui.page(this, root)
        video.setMediaController(MediaController(this).also { it.setAnchorView(video) })
        video.setVideoPath(intent.getStringExtra("path"))
        video.start()
    }
}
