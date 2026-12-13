package com.restream.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log

/** Keeps the last full error on the phone so it can be shared instead of guessed from a screenshot. */
object CrashLog {
    fun save(c: Context, stage: String, e: Throwable) {
        Log.e("RESTREAM", "failed at $stage", e)
        val version = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "?" }
        val report = "RESTREAM $version\n${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "Stage: $stage\n\n" + Log.getStackTraceString(e).take(6000)
        c.getSharedPreferences("rs", Context.MODE_PRIVATE).edit().putString("lastError", report).commit()
    }
    fun last(c: Context): String = c.getSharedPreferences("rs", Context.MODE_PRIVATE).getString("lastError", "") ?: ""
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { CrashLog.save(this, "crash on ${t.name}", e) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }
}
