package com.restream.app

import android.content.Context

/** Login tokens and authorised API calls (background threads only). */
object Session {
    const val API = "https://restream-api-9rl8.onrender.com"
    private fun prefs(c: Context) = c.getSharedPreferences("rs", Context.MODE_PRIVATE)
    fun loggedIn(c: Context) = prefs(c).getString("token", null) != null
    fun logout(c: Context) = prefs(c).edit().remove("token").remove("refresh").apply()
    private fun store(c: Context, t: Api.Tokens) = prefs(c).edit().putString("token", t.access).putString("refresh", t.refresh).apply()

    fun sign(c: Context, kind: String, email: String, password: String) {
        store(c, Api.auth(API, kind, email, password))
        Vault.save(c, email, password)
    }

    /** On an expired token: refresh it, or sign in again with the saved login. */
    fun <T> call(c: Context, f: (String) -> T): T {
        try { return f(prefs(c).getString("token", "") ?: "") } catch (e: Api.ApiError) {
            val m = e.message ?: ""
            if (!m.contains("token", true) && !m.contains("Unauthorized", true)) throw e
            val refreshed = try { Api.refresh(API, prefs(c).getString("refresh", "") ?: "") } catch (_: Exception) {
                val em = Vault.email(c); val pw = Vault.password(c)
                if (em.isEmpty() || pw.isEmpty()) throw e
                Api.auth(API, "login", em, pw)
            }
            store(c, refreshed)
            return f(refreshed.access)
        }
    }
}
