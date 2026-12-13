package com.restream.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Client for the Restream-3 backend (/api/...). Call from background threads only. */
object Api {
    class ApiError(msg: String) : Exception(msg)
    class Tokens(val access: String, val refresh: String)
    class Dest(val id: String, val name: String, val platform: String, val url: String)

    private fun request(base: String, path: String, method: String, token: String?, body: JSONObject?): String {
        val c = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 30000
        c.readTimeout = 60000
        c.setRequestProperty("Content-Type", "application/json")
        if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val m = try { JSONObject(text).optString("error") } catch (_: Exception) { "" }
            throw ApiError((if (m.isNotEmpty()) m else "HTTP $code") +
                (if (code == 404) " [$method $path]" else ""))
        }
        return text
    }

    private fun tokens(json: String): Tokens {
        val o = JSONObject(json)
        return Tokens(o.getString("accessToken"), o.getString("refreshToken"))
    }

    fun auth(base: String, kind: String, email: String, pw: String): Tokens {
        val b = JSONObject().put("email", email).put("password", pw)
        if (kind == "register") b.put("displayName", email.substringBefore('@').take(60))
        return tokens(request(base, "/api/auth/$kind", "POST", null, b))
    }

    fun refresh(base: String, refreshToken: String): Tokens =
        tokens(request(base, "/api/auth/refresh", "POST", null, JSONObject().put("refreshToken", refreshToken)))

    fun destinations(base: String, token: String): List<Dest> {
        val a: JSONArray = JSONObject(request(base, "/api/destinations", "GET", token, null)).getJSONArray("destinations")
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Dest(o.getString("id"), o.getString("name"), o.optString("platform"), o.getString("rtmpUrl"))
        }
    }

    fun addDestination(base: String, token: String, platform: String, name: String, url: String, key: String) {
        request(base, "/api/destinations", "POST", token,
            JSONObject().put("platform", platform).put("name", name).put("rtmpUrl", url).put("streamKey", key))
    }

    fun ingestUrl(base: String, token: String, id: String): String {
        val o = JSONObject(request(base, "/api/destinations/$id/credentials", "GET", token, null))
        return o.getString("rtmpUrl").trimEnd('/') + "/" + o.getString("streamKey")
    }
}
