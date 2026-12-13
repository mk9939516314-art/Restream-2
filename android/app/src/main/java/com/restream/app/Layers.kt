package com.restream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

/**
 * One source on the stream canvas. List order is z-order (index 0 is at the back).
 * fit: free | fit | fill | top | bottom. In "free" mode cx/cy/w are fractions of the frame.
 */
data class Layer(
    var id: Long,
    var type: String,            // screen | image | text | url | subs | qr
    var text: String = "",
    var label: String = "",
    var uri: String = "",
    var cx: Float = 0.5f,
    var cy: Float = 0.5f,
    var w: Float = 0.5f,
    var rot: Float = 0f,
    var fit: String = "free",
    var visible: Boolean = true,
    var locked: Boolean = false
) {
    fun signature() = "$type|$text|$label|$uri"
    fun title() = when (type) {
        "screen" -> "Screen capture"; "image" -> "Picture"; "text" -> "Text: $text"
        "url" -> "Link: $text"; "subs" -> "Badge: $text"; else -> "QR code"
    }
    fun toJson(): JSONObject = JSONObject().put("id", id).put("type", type).put("text", text).put("label", label)
        .put("uri", uri).put("cx", cx.toDouble()).put("cy", cy.toDouble()).put("w", w.toDouble())
        .put("rot", rot.toDouble()).put("fit", fit).put("visible", visible).put("locked", locked)

    /** Centre x, centre y, width, height in frame pixels. `aspect` is the content's width / height. */
    fun box(aspect: Float, fw: Float, fh: Float): FloatArray {
        val frame = fw / fh
        return when (fit) {
            "fit" -> if (aspect >= frame) floatArrayOf(fw / 2, fh / 2, fw, fw / aspect) else floatArrayOf(fw / 2, fh / 2, fh * aspect, fh)
            "fill" -> if (aspect >= frame) floatArrayOf(fw / 2, fh / 2, fh * aspect, fh) else floatArrayOf(fw / 2, fh / 2, fw, fw / aspect)
            "top", "bottom" -> {
                var bw = fw; var bh = fw / aspect
                if (bh > fh / 2) { bh = fh / 2; bw = bh * aspect }
                floatArrayOf(fw / 2, if (fit == "top") bh / 2 else fh - bh / 2, bw, bh)
            }
            else -> floatArrayOf(cx * fw, cy * fh, w * fw, w * fw / aspect)
        }
    }

    /** Switch to free mode keeping exactly what is visible now (done when a finger grabs the layer). */
    fun makeFree(aspect: Float, fw: Float, fh: Float) {
        if (fit == "free") return
        val b = box(aspect, fw, fh)
        cx = b[0] / fw; cy = b[1] / fh; w = b[2] / fw; fit = "free"
    }

    companion object {
        fun newId() = System.nanoTime()
        fun screen() = Layer(1L, "screen", fit = "fit")
        fun fromJson(o: JSONObject) = Layer(o.getLong("id"), o.getString("type"), o.optString("text"), o.optString("label"),
            o.optString("uri"), o.optDouble("cx", 0.5).toFloat(), o.optDouble("cy", 0.5).toFloat(), o.optDouble("w", 0.5).toFloat(),
            o.optDouble("rot", 0.0).toFloat(), o.optString("fit", "free"), o.optBoolean("visible", true), o.optBoolean("locked", false))
    }
}

/** Saved layout, shared between the Studio editor and the live compositor (same process). */
object Scene {
    @Volatile var live: List<Layer> = listOf(Layer.screen())
    @Volatile var hideScreen = false
    @Volatile var onChange: (() -> Unit)? = null

    private fun prefs(c: Context) = c.getSharedPreferences("rs", Context.MODE_PRIVATE)

    fun load(c: Context): MutableList<Layer> {
        val list = try {
            val a = JSONArray(prefs(c).getString("layers", "[]") ?: "[]")
            (0 until a.length()).map { Layer.fromJson(a.getJSONObject(it)) }.toMutableList()
        } catch (_: Exception) { mutableListOf() }
        if (list.none { it.type == "screen" }) list.add(0, Layer.screen())
        publish(list)
        return list
    }

    fun publish(list: List<Layer>) { live = list.map { it.copy() }; onChange?.invoke() }

    fun save(c: Context, list: List<Layer>) {
        val a = JSONArray(); list.forEach { a.put(it.toJson()) }
        prefs(c).edit().putString("layers", a.toString()).apply()
        publish(list)
    }

    val presets = listOf("Full screen", "Fill frame", "Screen on top", "Screen at bottom", "Screen in centre card")
    fun preset(list: List<Layer>, i: Int) {
        val s = list.firstOrNull { it.type == "screen" } ?: return
        s.rot = 0f; s.visible = true; s.locked = false
        when (i) {
            0 -> s.fit = "fit"
            1 -> s.fit = "fill"
            2 -> s.fit = "top"
            3 -> s.fit = "bottom"
            else -> { s.fit = "free"; s.cx = 0.5f; s.cy = 0.5f; s.w = 0.86f }
        }
    }
}

/** Turns non-screen layers into bitmaps (used by both the Studio preview and the encoder). */
object LayerRenderer {
    private val ACCENT = Color.parseColor("#7C6CF2")
    private val DARK = Color.argb(225, 18, 22, 32)

    private fun pill(lines: List<Pair<String, Float>>, bg: Int): Bitmap {
        val paints = lines.map { (_, size) -> Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size; color = Color.WHITE; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) } }
        val padX = 40f; val padY = 24f
        val w = (lines.indices.maxOf { paints[it].measureText(lines[it].first) } + padX * 2).toInt().coerceIn(140, 2000)
        val h = (lines.indices.sumOf { (paints[it].textSize * 1.25).toInt() } + padY * 2).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        cv.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), h / 2.6f, h / 2.6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg })
        var y = padY
        lines.forEachIndexed { i, line ->
            y += paints[i].textSize
            cv.drawText(line.first, padX, y - paints[i].textSize * 0.08f, paints[i])
            y += paints[i].textSize * 0.25f
        }
        return bmp
    }

    private fun qr(data: String): Bitmap {
        val m = QRCodeWriter().encode(data.ifEmpty { "https://" }, BarcodeFormat.QR_CODE, 400, 400, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(400 * 400) { if (m.get(it % 400, it / 400)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, 400, 400, Bitmap.Config.ARGB_8888)
    }

    private fun picture(c: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private val cache = HashMap<String, Bitmap>()

    @Synchronized
    fun bitmap(c: Context, l: Layer): Bitmap? {
        cache[l.signature()]?.let { return it }
        val bmp = try {
            when (l.type) {
                "text" -> pill(listOf(l.text.ifEmpty { "Your text" } to 64f), DARK)
                "url" -> pill(listOf(l.text.ifEmpty { "yoursite.com" } to 58f), ACCENT)
                "subs" -> pill(listOf(l.text.ifEmpty { "0" } to 80f, l.label.ifEmpty { "SUBSCRIBERS" } to 34f), DARK)
                "qr" -> qr(l.text)
                "image" -> picture(c, Uri.parse(l.uri))
                else -> null
            }
        } catch (_: Throwable) { null }
        if (bmp != null) { if (cache.size > 40) cache.clear(); cache[l.signature()] = bmp }
        return bmp
    }
}
