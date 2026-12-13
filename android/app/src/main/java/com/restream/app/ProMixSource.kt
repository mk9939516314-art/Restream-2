package com.restream.app

import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import com.pedro.encoder.Frame
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Clean microphone + game-audio mixer.
 * - Copies every PCM chunk immediately (the capture buffers are reused by the library, which causes crackling).
 * - Mixes real 16-bit samples with per-source gain and a clamp (no byte-wise adding).
 * - Never stalls: if one source is late, the other is sent alone so audio never cuts out.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class ProMixSource(mp: MediaProjection) : AudioSource() {
    @Volatile var micGain = 1f
    @Volatile var gameGain = 1f
    @Volatile var peak = 0f   // 0..1, for level meters

    private val mic = MicrophoneSource(audioSource = MediaRecorder.AudioSource.DEFAULT)
    private val game = InternalAudioSource(mp)
    private val micQ = LinkedBlockingQueue<Frame>(32)
    private val gameQ = LinkedBlockingQueue<Frame>(32)
    @Volatile private var running = false
    private var worker: Thread? = null

    private fun copyOf(f: Frame): Frame =
        Frame(f.buffer.copyOfRange(f.offset, f.offset + f.size), 0, f.size, f.timeStamp)
    private fun push(q: LinkedBlockingQueue<Frame>, f: Frame) {
        val c = copyOf(f)
        if (!q.offer(c)) { q.poll(); q.offer(c) }   // drop oldest, keep newest
    }

    override fun create(sampleRate: Int, isStereo: Boolean, echoCanceler: Boolean, noiseSuppressor: Boolean): Boolean =
        mic.init(sampleRate, isStereo, echoCanceler, noiseSuppressor) &&
            game.init(sampleRate, isStereo, echoCanceler, noiseSuppressor)

    override fun start(getMicrophoneData: GetMicrophoneData) {
        this.getMicrophoneData = getMicrophoneData
        if (running) return
        micQ.clear(); gameQ.clear()
        mic.start(object : GetMicrophoneData { override fun inputPCMData(frame: Frame) { push(micQ, frame) } })
        game.start(object : GetMicrophoneData { override fun inputPCMData(frame: Frame) { push(gameQ, frame) } })
        running = true
        worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            loop()
        }, "pro-mix").also { it.start() }
    }

    private fun loop() {
        while (running) {
            try {
                // Whichever source has data first drives the clock; the other is mixed in if available.
                var m = micQ.poll(0, TimeUnit.MILLISECONDS)
                var g = gameQ.poll(0, TimeUnit.MILLISECONDS)
                if (m == null && g == null) {
                    m = micQ.poll(12, TimeUnit.MILLISECONDS)
                    if (m == null) g = gameQ.poll(12, TimeUnit.MILLISECONDS) else g = gameQ.poll(0, TimeUnit.MILLISECONDS)
                    if (m == null && g == null) continue
                }
                val base = m ?: g!!
                val n = base.size and 1.inv()
                val out = ByteArray(n)
                val mg = micGain; val gg = gameGain
                var pk = 0
                var i = 0
                while (i < n) {
                    var s = 0f
                    if (m != null && i + 1 < m.size) s += ((m.buffer[i].toInt() and 0xff) or (m.buffer[i + 1].toInt() shl 8)).toShort() * mg
                    if (g != null && i + 1 < g.size) s += ((g.buffer[i].toInt() and 0xff) or (g.buffer[i + 1].toInt() shl 8)).toShort() * gg
                    val v = s.toInt().coerceIn(-32768, 32767)
                    out[i] = (v and 0xff).toByte(); out[i + 1] = ((v shr 8) and 0xff).toByte()
                    val a = if (v < 0) -v else v
                    if (a > pk) pk = a
                    i += 2
                }
                peak = pk / 32768f
                getMicrophoneData?.inputPCMData(Frame(out, 0, n, base.timeStamp))
            } catch (_: InterruptedException) { return } catch (_: Exception) {}
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        getMicrophoneData = null
        try { mic.stop() } catch (_: Exception) {}
        try { game.stop() } catch (_: Exception) {}
        worker?.interrupt(); worker = null
    }

    override fun release() { try { mic.release() } catch (_: Exception) {}; try { game.release() } catch (_: Exception) {} }
    override fun isRunning(): Boolean = running
}
