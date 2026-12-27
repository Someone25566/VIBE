package com.vibe.music

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedList
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-output: the main ExoPlayer plays on the "main" device (setPreferredAudioDevice) and a copy of
 * the very same PCM stream (a pass-through tee in the audio sink) is written to a second AudioTrack that
 * is pinned to another device. One decoder, so both outputs can never drift apart; only the hardware
 * latency of the two devices differs, which the user trims with the delay slider.
 */
object VibeMulti {
    /** The main track buffers this much, so the copy has to wait the same time to line up with it. */
    const val MAIN_BUFFER_US = 500_000L
    private const val MAX_QUEUE_MS = 3000

    @Volatile var on = false
    @Volatile var secKey = ""
    @Volatile var priKey = ""
    @Volatile var delayMs = 0

    /** Current player volume (sleep fade, crossfade, pause fade) so the copy fades together with the main output. */
    @Volatile var gain = 1f

    private val lock = Object()
    private var appCtx: Context? = null
    private var track: AudioTrack? = null
    private var writer: Thread? = null
    private var gen = 0
    private var rate = 44100
    private var ch = 2
    private var inEnc = C.ENCODING_PCM_16BIT
    private var float = false
    private var frameBytes = 4
    private var playing = false
    private val queue = LinkedList<ByteArray>()
    private var queued = 0
    @Volatile var lastError = ""

    fun init(c: Context) {
        appCtx = c.applicationContext
    }

    private fun typeName(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headphones"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB audio"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth LE"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line out"
        AudioDeviceInfo.TYPE_DOCK -> "Dock"
        AudioDeviceInfo.TYPE_AUX_LINE -> "Aux"
        else -> "Other"
    }

    private fun usable(d: AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        AudioDeviceInfo.TYPE_FM, AudioDeviceInfo.TYPE_BUS, AudioDeviceInfo.TYPE_IP -> false
        else -> true
    }

    private fun keyOf(d: AudioDeviceInfo): String = d.type.toString() + "|" + (d.productName?.toString() ?: "")

    private fun outputs(c: Context): List<AudioDeviceInfo> {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { usable(it) }
    }

    fun find(c: Context, key: String): AudioDeviceInfo? {
        if (key.isEmpty()) return null
        return outputs(c).firstOrNull { keyOf(it) == key }
    }

    fun listJson(c: Context): String {
        val a = JSONArray()
        for (d in outputs(c)) {
            val o = JSONObject()
            o.put("key", keyOf(d))
            val n = d.productName?.toString() ?: ""
            val tn = typeName(d.type)
            o.put("name", if (n.isEmpty() || n.equals(android.os.Build.MODEL, true)) tn else "$n ($tn)")
            a.put(o)
        }
        return a.toString()
    }

    /** JSON from the UI: {on, pri, sec, delay}. */
    fun configure(json: String) {
        val wasOn = on
        val wasSec = secKey
        val wasPri = priKey
        try {
            val o = JSONObject(json)
            on = o.optBoolean("on", false)
            priKey = o.optString("pri", "")
            secKey = o.optString("sec", "")
            delayMs = o.optInt("delay", 0).coerceIn(0, 500)
        } catch (_: Throwable) {
            return
        }
        if (wasOn == on && wasSec == secKey && wasPri == priKey && track != null) delayChanged() else rebuild()
    }

    private fun secondaryDevice(): AudioDeviceInfo? {
        val c = appCtx ?: return null
        if (!on || secKey.isEmpty() || secKey == priKey) return null
        return find(c, secKey)
    }

    fun setPlaying(p: Boolean) {
        synchronized(lock) {
            playing = p
            try {
                val t = track
                if (t != null) if (p) t.play() else t.pause()
            } catch (_: Throwable) {
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun newProcessor(): TeeAudioProcessor = TeeAudioProcessor(sink)

    private fun release() {
        gen++
        writer = null
        try {
            track?.pause()
        } catch (_: Throwable) {
        }
        try {
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
        queue.clear()
        queued = 0
        lock.notifyAll()
    }

    /** Called with the current stream format: (re)creates the second track. */
    private fun rebuild() {
        synchronized(lock) {
            release()
            if (!on) return
            val dev = secondaryDevice() ?: return
            if (ch != 1 && ch != 2) return
            try {
                val enc = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
                val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(rate, mask, enc)
                val want = (rate.toLong() * frameBytes * 400 / 1000).toInt()
                val t = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(AudioFormat.Builder().setEncoding(enc).setSampleRate(rate).setChannelMask(mask).build())
                    .setBufferSizeInBytes(max(minBuf, want))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                t.setPreferredDevice(dev)
                track = t
                lastError = ""
                pushSilence(MAIN_BUFFER_US / 1000 + delayMs)
                appliedDelay = delayMs
                if (playing) t.play()
                val g = ++gen
                val th = Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    run(t, g)
                }, "vibe-multiout")
                th.isDaemon = true
                writer = th
                th.start()
            } catch (e: Throwable) {
                lastError = e.message ?: "error"
                track = null
            }
        }
    }

    private fun pushSilence(ms: Long) {
        var bytes = (rate.toLong() * frameBytes * ms / 1000).toInt()
        bytes -= bytes % frameBytes
        while (bytes > 0) {
            val n = min(bytes, 8192 - 8192 % frameBytes)
            queue.add(ByteArray(n))
            queued += n
            bytes -= n
        }
    }

    private fun dropMs(ms: Long) {
        var bytes = (rate.toLong() * frameBytes * ms / 1000).toInt()
        while (bytes > 0 && queue.isNotEmpty()) {
            val b = queue.removeFirst()
            queued -= b.size
            bytes -= b.size
        }
    }

    private var appliedDelay = 0
    fun delayChanged() {
        synchronized(lock) {
            if (track == null) {
                appliedDelay = delayMs
                return
            }
            val d = delayMs - appliedDelay
            appliedDelay = delayMs
            if (d > 0) pushSilence(d.toLong()) else if (d < 0) dropMs((-d).toLong())
            lock.notifyAll()
        }
    }

    private fun run(t: AudioTrack, g: Int) {
        val buf = ByteArray(16384 - 16384 % 8)
        while (true) {
            var n = 0
            synchronized(lock) {
                while (g == gen && queue.isEmpty()) {
                    try {
                        lock.wait(500)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                if (g != gen) return
                while (n + 8 <= buf.size && queue.isNotEmpty()) {
                    val b = queue.first
                    val take = min(b.size, buf.size - n)
                    System.arraycopy(b, 0, buf, n, take)
                    n += take
                    queued -= take
                    if (take == b.size) queue.removeFirst() else queue[0] = b.copyOfRange(take, b.size)
                }
                n -= n % frameBytes
            }
            if (n <= 0) continue
            applyGain(buf, n)
            val r = try {
                t.write(buf, 0, n)
            } catch (_: Throwable) {
                -1
            }
            if (r < 0) {
                // Device went away (e.g. Bluetooth switched off): stop quietly, the service retries on the next device change.
                synchronized(lock) {
                    if (g == gen) lastError = "write"
                }
                return
            }
        }
    }

    private fun applyGain(b: ByteArray, n: Int) {
        val g = gain
        if (g >= 0.999f) return
        val bb = ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN)
        if (float) {
            var i = 0
            while (i + 4 <= n) {
                bb.putFloat(i, bb.getFloat(i) * g)
                i += 4
            }
        } else {
            var i = 0
            while (i + 2 <= n) {
                bb.putShort(i, (bb.getShort(i) * g).toInt().toShort())
                i += 2
            }
        }
    }

    @OptIn(UnstableApi::class)
    private val sink = object : TeeAudioProcessor.AudioBufferSink {
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            rate = if (sampleRateHz > 0) sampleRateHz else 44100
            ch = max(1, channelCount)
            inEnc = encoding
            float = encoding == C.ENCODING_PCM_FLOAT
            frameBytes = ch * (if (float) 4 else 2)
            appliedDelay = delayMs
            if (on) rebuild() else synchronized(lock) { release() }
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            if (!on || track == null) return
            val src = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val out: ByteArray
            when (inEnc) {
                C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT -> {
                    out = ByteArray(src.remaining())
                    src.get(out)
                }
                C.ENCODING_PCM_24BIT -> {
                    val n = src.remaining() / 3
                    out = ByteArray(n * 2)
                    for (i in 0 until n) {
                        val p = src.position() + i * 3
                        out[i * 2] = src.get(p + 1)
                        out[i * 2 + 1] = src.get(p + 2)
                    }
                }
                C.ENCODING_PCM_32BIT -> {
                    val n = src.remaining() / 4
                    out = ByteArray(n * 2)
                    for (i in 0 until n) {
                        val p = src.position() + i * 4
                        out[i * 2] = src.get(p + 2)
                        out[i * 2 + 1] = src.get(p + 3)
                    }
                }
                else -> return
            }
            synchronized(lock) {
                if (track == null) return
                if (queued > rate * frameBytes * MAX_QUEUE_MS / 1000) {
                    // Writer is stuck (device hiccup): drop the backlog rather than grow forever or stall the player.
                    queue.clear()
                    queued = 0
                }
                queue.add(out)
                queued += out.size
                lock.notifyAll()
            }
        }
    }
}
