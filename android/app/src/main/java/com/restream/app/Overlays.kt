package com.restream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject

/** One on-stream overlay. x/y/size are percentages of the stream frame. */
class Overlay(
    var type: String,          // text | url | subs | qr | image
    var text: String = "",     // text / url / qr data / subs value
    var label: String = "",    // subs label
    var imageUri: String = "", // image
    var x: Float = 5f,
    var y: Float = 5f,
    var size: Float = 25f,     // width as % of stream width
    var enabled: Boolean = true
) {
    fun toJson() = JSONObject().put("type", type).put("text", text).put("label", label)
        .put("imageUri", imageUri).put("x", x.toDouble()).put("y", y.toDouble())
        .put("size", size.toDouble()).put("enabled", enabled)
    companion object {
        fun fromJson(o: JSONObject) = Overlay(o.getString("type"), o.optString("text"), o.optString("label"),
            o.optString("imageUri"), o.optDouble("x", 5.0).toFloat(), o.optDouble("y", 5.0).toFloat(),
            o.optDouble("size", 25.0).toFloat(), o.optBoolean("enabled", true))
    }
}

object OverlayStore {
    fun load(c: Context): MutableList<Overlay> {
        val raw = c.getSharedPreferences("rs", Context.MODE_PRIVATE).getString("overlays", "[]") ?: "[]"
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { Overlay.fromJson(a.getJSONObject(it)) }.toMutableList()
        } catch (_: Exception) { mutableListOf() }
    }
    fun save(c: Context, list: List<Overlay>) {
        val a = JSONArray(); list.forEach { a.put(it.toJson()) }
        c.getSharedPreferences("rs", Context.MODE_PRIVATE).edit().putString("overlays", a.toString()).apply()
    }
}

/** Draws overlay bitmaps (text pills, URL bar, subscriber badge, QR, picture). */
object OverlayRenderer {
    private fun pill(lines: List<Pair<String, Float>>, bg: Int, fg: Int, accent: Int? = null): Bitmap {
        val paints = lines.map { (_, size) ->
            Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; color = fg; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        }
        val padX = 36f; val padY = 22f
        val w = (lines.indices.maxOf { paints[it].measureText(lines[it].first) } + padX * 2).toInt().coerceAtLeast(120)
        val h = (lines.indices.sumOf { (paints[it].textSize * 1.25).toInt() } + padY * 2).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        cv.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), h / 2.4f, h / 2.4f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg })
        if (accent != null) cv.drawRoundRect(RectF(0f, 0f, 14f, h.toFloat()), 7f, 7f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent })
        var y = padY
        for (i in lines.indices) {
            y += paints[i].textSize
            paints[i].apply { if (i > 0 && accent != null) color = Color.parseColor("#C9D1DE") }
            cv.drawText(lines[i].first, padX, y - paints[i].textSize * 0.08f, paints[i])
            y += paints[i].textSize * 0.25f
        }
        return bmp
    }

    private fun qr(data: String): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(data.ifEmpty { "https://" }, BarcodeFormat.QR_CODE, 400, 400, hints)
        val px = IntArray(400 * 400) { if (m.get(it % 400, it / 400)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, 400, 400, Bitmap.Config.ARGB_8888)
    }

    fun render(c: Context, o: Overlay): Bitmap? = try {
        when (o.type) {
            "text" -> pill(listOf(o.text.ifEmpty { "Your text" } to 64f), Color.argb(215, 13, 15, 20), Color.WHITE, Color.parseColor("#FF5A36"))
            "url" -> pill(listOf(o.text.ifEmpty { "yoursite.com" } to 58f), Color.argb(225, 255, 90, 54), Color.WHITE)
            "subs" -> pill(listOf(o.text.ifEmpty { "0" } to 80f, o.label.ifEmpty { "SUBSCRIBERS" } to 34f),
                Color.argb(215, 13, 15, 20), Color.WHITE, Color.parseColor("#2ECC71"))
            "qr" -> qr(o.text)
            "image" -> c.contentResolver.openInputStream(Uri.parse(o.imageUri))?.use {
                android.graphics.BitmapFactory.decodeStream(it)?.let { b ->
                    val s = 800f / maxOf(b.width, b.height).coerceAtLeast(1)
                    if (s < 1f) Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true) else b
                }
            }
            else -> null
        }
    } catch (_: Exception) { null }
}
