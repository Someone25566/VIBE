package com.vibe.music

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real-time audio analysis for the Now Playing visualizers.
 *
 * The samples are copied from the PCM stream that ExoPlayer is playing (a pass-through
 * [TeeAudioProcessor] inside the audio sink), so this needs NO RECORD_AUDIO permission, unlike
 * android.media.audiofx.Visualizer, and it works on every device / audio output.
 *
 * Audio thread  -> [sink] writes mono samples into a ring buffer (cheap, and skipped entirely when
 *                  nobody asked for data during the last 1.5 s, e.g. visualizer switched off).
 * UI bridge     -> [snapshot] runs the FFT on demand and returns one compact string for the WebView.
 */
object VibeViz {
    private const val RING = 1 shl 15          // 32768 mono samples (~0.7 s at 48 kHz)
    private const val MASK = RING - 1
    private const val FFT_N = 2048
    private const val BANDS = 44
    private const val WAVE_N = 96
    private const val F_MIN = 50.0
    private const val F_MAX = 16000.0

    /** The audio reaches the speaker a little after it passes through the sink; look back by this much. */
    private const val LOOKBACK_MS = 140L

    private val ring = FloatArray(RING)

    @Volatile private var writePos = 0L
    @Volatile private var sampleRate = 44100
    @Volatile private var lastWriteAt = 0L
    @Volatile private var lastPollAt = 0L

    // Scratch buffers, only touched from the bridge thread (snapshot is synchronized).
    private val re = DoubleArray(FFT_N)
    private val im = DoubleArray(FFT_N)
    private val win = DoubleArray(FFT_N) { 0.5 - 0.5 * cos(2.0 * PI * it / (FFT_N - 1)) }
    private val raw = FloatArray(FFT_N)
    private val bandVal = FloatArray(BANDS)
    private val cosT = DoubleArray(FFT_N / 2) { cos(2.0 * PI * it / FFT_N) }
    private val sinT = DoubleArray(FFT_N / 2) { -sin(2.0 * PI * it / FFT_N) }
    private val sb = StringBuilder(1024)

    /** Pass-through tap for ExoPlayer's audio sink. */
    @OptIn(UnstableApi::class)
    fun newProcessor(): TeeAudioProcessor = TeeAudioProcessor(sink)

    @OptIn(UnstableApi::class)
    private val sink = object : TeeAudioProcessor.AudioBufferSink {
        private var enc = C.ENCODING_PCM_16BIT
        private var ch = 2

        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            sampleRate = if (sampleRateHz > 0) sampleRateHz else 44100
            ch = max(1, channelCount)
            enc = encoding
            // New stream or a seek: forget the old samples so the bars do not show the previous position.
            java.util.Arrays.fill(ring, 0f)
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPollAt > 1500L) return // visualizer is off / hidden: no work at all
            val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            var wp = writePos
            when (enc) {
                C.ENCODING_PCM_16BIT -> {
                    val frame = 2 * ch
                    val inv = 1f / (32768f * ch)
                    while (b.remaining() >= frame) {
                        var s = 0
                        for (c in 0 until ch) s += b.short.toInt()
                        ring[(wp and MASK.toLong()).toInt()] = s * inv
                        wp++
                    }
                }
                C.ENCODING_PCM_FLOAT -> {
                    val frame = 4 * ch
                    val inv = 1f / ch
                    while (b.remaining() >= frame) {
                        var s = 0f
                        for (c in 0 until ch) s += b.float
                        ring[(wp and MASK.toLong()).toInt()] = s * inv
                        wp++
                    }
                }
                else -> return
            }
            writePos = wp
            lastWriteAt = now
        }
    }

    /**
     * "level,bass,b0,...,b43|w0,...,w95"  (everything is an integer)
     *   level / bass : 0..100 overall loudness and low-end energy
     *   b            : 0..100 spectrum, log-spaced 50 Hz..16 kHz
     *   w            : -100..100 oscilloscope waveform
     */
    @Synchronized
    fun snapshot(): String {
        val now = SystemClock.elapsedRealtime()
        lastPollAt = now
        val rate = sampleRate
        val wp = writePos
        val silent = now - lastWriteAt > 320L || wp < FFT_N + 64
        sb.setLength(0)
        if (silent) {
            sb.append("0,0")
            for (i in 0 until BANDS) sb.append(",0")
            sb.append('|')
            for (i in 0 until WAVE_N) sb.append(if (i == 0) "0" else ",0")
            return sb.toString()
        }

        // Window ending LOOKBACK_MS before the newest sample.
        val back = (rate * LOOKBACK_MS / 1000L).toInt()
        val end = wp - back
        val start = end - FFT_N
        var sumSq = 0.0
        for (i in 0 until FFT_N) {
            val v = ring[((start + i) and MASK.toLong()).toInt()]
            raw[i] = v
            sumSq += v.toDouble() * v
        }
        val rms = sqrt(sumSq / FFT_N)

        // ---- spectrum ----
        for (i in 0 until FFT_N) {
            re[i] = raw[i] * win[i]
            im[i] = 0.0
        }
        fft()
        val half = FFT_N / 2
        val binHz = rate.toDouble() / FFT_N
        val norm = 4.0 / FFT_N // a full-scale sine -> magnitude 1.0
        val fMax = min(F_MAX, rate * 0.46)
        val ratio = (fMax / F_MIN).pow(1.0 / BANDS)
        for (k in 0 until BANDS) {
            val lo = F_MIN * ratio.pow(k.toDouble())
            val hi = lo * ratio
            val centre = sqrt(lo * hi)
            var mag: Double
            val b0 = lo / binHz
            val b1 = hi / binHz
            if (b1 - b0 < 1.0) {
                // narrower than one FFT bin: interpolate at the band centre
                val x = centre / binHz
                val i0 = min(half - 2, x.toInt())
                val fr = x - i0
                mag = mag(i0) * (1 - fr) + mag(i0 + 1) * fr
            } else {
                var m = 0.0
                for (i in b0.toInt()..min(half - 1, b1.toInt())) m = max(m, mag(i))
                mag = m
            }
            val db = 20.0 * log10(mag * norm + 1e-9)
            // Music falls ~3 dB per octave towards the treble; tilt it so all bars use the same range.
            val tilt = 3.0 * (ln2(centre / 100.0))
            val v = ((db + tilt + 66.0) / 60.0).coerceIn(0.0, 1.0)
            bandVal[k] = v.toFloat()
        }
        var bass = 0f
        for (k in 0 until 5) bass += bandVal[k]
        bass /= 5f
        val level = (sqrt(rms) * 1.9).coerceIn(0.0, 1.0)

        sb.append((level * 100).toInt()).append(',').append((bass * 100).toInt())
        for (k in 0 until BANDS) sb.append(',').append((bandVal[k] * 100f).toInt())
        sb.append('|')

        // ---- waveform: trigger on a rising zero crossing so the line stays steady ----
        val span = 1024
        var trig = 0
        val limit = FFT_N - span
        for (i in 1 until limit) {
            if (raw[i - 1] < 0f && raw[i] >= 0f) {
                trig = i
                break
            }
        }
        val step = span / WAVE_N
        var peak = 0.02f
        for (i in 0 until WAVE_N) {
            var s = 0f
            for (j in 0 until step) s += raw[trig + i * step + j]
            val v = s / step
            raw[i] = v // reuse the head of the scratch buffer, the FFT is done
            if (abs(v) > peak) peak = abs(v)
        }
        // Gentle makeup gain so quiet songs still draw a readable wave (capped, no clipping).
        val gain = min(0.95f / peak, 3.2f)
        for (i in 0 until WAVE_N) {
            if (i > 0) sb.append(',')
            sb.append((raw[i] * gain * 100f).toInt().coerceIn(-100, 100))
        }
        return sb.toString()
    }

    private fun mag(i: Int): Double = sqrt(re[i] * re[i] + im[i] * im[i])

    private fun ln2(x: Double): Double = kotlin.math.ln(x) / 0.6931471805599453

    /** In-place radix-2 FFT on [re]/[im]. */
    private fun fft() {
        val n = FFT_N
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val halfLen = len shr 1
            val tStep = n / len
            var i = 0
            while (i < n) {
                var k = 0
                for (m in 0 until halfLen) {
                    val wr = cosT[k]
                    val wi = sinT[k]
                    val a = i + m
                    val b = a + halfLen
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    k += tStep
                }
                i += len
            }
            len = len shl 1
        }
    }
}
