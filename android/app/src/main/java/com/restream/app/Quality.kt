package com.restream.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build

/** Stream quality settings and the single place that starts the streaming service. */
object Quality {
    val resolutions = listOf("480p" to 854, "720p" to 1280, "1080p" to 1920, "1440p" to 2560)
    val bitrates = listOf(1000, 1500, 2500, 3500, 4500, 6000, 9000, 12000, 16000, 20000)
    val audios = listOf("Mic + game sound" to "mix", "Game sound only" to "game", "Mic only" to "mic", "Silent" to "off")

    fun prefs(c: Context) = c.getSharedPreferences("rs", Context.MODE_PRIVATE)
    fun recommended(res: Int, fps: Int): Int {
        val base = when { res >= 2560 -> 12000; res >= 1920 -> 6000; res >= 1280 -> 3000; else -> 1500 }
        return if (fps >= 60) base * 3 / 2 else base
    }
    fun res(c: Context) = prefs(c).getInt("res", 1280).coerceAtMost(2560)
    fun fps(c: Context) = prefs(c).getInt("fps", 30)
    fun kbps(c: Context) = prefs(c).getInt("kbps", recommended(res(c), fps(c)))
    fun aspect(c: Context) = prefs(c).getString("aspect", "9:16") ?: "9:16"
    fun name(c: Context) = resolutions.firstOrNull { it.second == res(c) }?.first ?: "720p"

    /** url == null records to My Videos without going live. */
    fun start(a: Activity, resultCode: Int, data: Intent, url: String?) {
        val p = prefs(a)
        val i = Intent(a, StreamService::class.java).putExtra("code", resultCode).putExtra("data", data)
            .putExtra("long", res(a)).putExtra("fps", fps(a)).putExtra("bitrate", kbps(a) * 1000)
            .putExtra("aspect", aspect(a)).putExtra("audio", p.getString("audio", "mix"))
            .putExtra("abr", p.getBoolean("abr", true)).putExtra("kf", p.getInt("kf", 2))
        if (url != null) i.putExtra("url", url)
        if (Build.VERSION.SDK_INT >= 26) a.startForegroundService(i) else a.startService(i)
    }
}
