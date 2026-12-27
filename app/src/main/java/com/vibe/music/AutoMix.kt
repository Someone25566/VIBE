package com.vibe.music

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import com.google.common.util.concurrent.MoreExecutors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Metadata-driven transition planner used by AutoMix.
 *
 * This is NOT audio analysis. BPM and key are only read from tags the file already carries
 * (ID3 TBPM / TKEY, Vorbis BPM / KEY / INITIALKEY). Files without tags simply get a
 * duration-based transition. Tempo is never time-stretched; BPM only decides how long the
 * overlap is and snaps it to whole bars.
 */
@UnstableApi
class AutoMix(private val context: Context) {
    data class Info(val bpm: Float, val camelot: Int, val minor: Boolean)

    private val cache = object : LinkedHashMap<String, Info?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Info?>?) = size > 64
    }
    private val pendingIds = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var released = false

    fun known(id: String) = cache.containsKey(id)
    fun info(id: String): Info? = cache[id]

    /** Reads tags once per track, asynchronously. Safe to call every tick. */
    fun prefetch(item: MediaItem) {
        val id = item.mediaId
        if (released || id.isEmpty() || cache.containsKey(id) || !pendingIds.add(id)) return
        try {
            val f = MetadataRetriever.retrieveMetadata(context, item)
            f.addListener({
                var bpm = 0f
                var key: String? = null
                try {
                    val groups = f.get()
                    for (i in 0 until groups.length) {
                        val md = groups.get(i).getFormat(0).metadata ?: continue
                        for (j in 0 until md.length()) {
                            when (val e = md.get(j)) {
                                is TextInformationFrame -> {
                                    val v = e.values.firstOrNull()
                                    if (e.id == "TBPM" && v != null) bpm = v.trim().toFloatOrNull() ?: bpm
                                    if (e.id == "TKEY" && v != null) key = v.trim()
                                }
                                is VorbisComment -> when (e.key.uppercase()) {
                                    "BPM", "TEMPO" -> bpm = e.value.trim().toFloatOrNull() ?: bpm
                                    "KEY", "INITIALKEY" -> key = e.value.trim()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                val k = parseKey(key)
                val result = if (bpm in 50f..220f || k != null) {
                    Info(if (bpm in 50f..220f) bpm else 0f, k?.first ?: 0, k?.second ?: false)
                } else null
                main.post {
                    pendingIds.remove(id)
                    if (!released) cache[id] = result
                }
            }, MoreExecutors.directExecutor())
        } catch (_: Exception) {
            pendingIds.remove(id)
            cache[id] = null
        }
    }

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        cache.clear()
        pendingIds.clear()
    }

    /**
     * Picks the overlap length in ms for curDur -> nextDur. [baseMs] is the user's setting.
     * Result is always within [1500, baseMs] and at most 40% of the shorter track.
     */
    fun plan(a: Info?, b: Info?, curDur: Long, nextDur: Long, baseMs: Long): Long {
        var d = baseMs.toDouble()
        val shorter = if (nextDur > 0) min(curDur, nextDur) else curDur
        d = min(d, shorter * 0.4)
        val bpmA = a?.bpm ?: 0f
        val bpmB = b?.bpm ?: 0f
        if (bpmA > 0f && bpmB > 0f) {
            val gap = abs(bpmA - bpmB) / bpmA
            // Tempos that clash sound messy when overlapped for long; blend quickly instead.
            if (gap > 0.12f) d *= 0.5 else if (gap > 0.06f) d *= 0.75
            // Snap the overlap to whole bars of the outgoing song so the blend ends on a bar line.
            val bar = 4.0 * 60000.0 / bpmA
            val bars = max(1.0, Math.floor(d / bar))
            val snapped = bars * bar
            if (snapped >= 1500.0 && snapped <= d * 1.05) d = snapped
        }
        if (a != null && b != null && a.camelot > 0 && b.camelot > 0 && !compatible(a, b)) d *= 0.6
        return d.roundToLong().coerceIn(1500L, max(1500L, baseMs))
    }

    private fun compatible(a: Info, b: Info): Boolean {
        if (a.camelot == b.camelot) return true // same number: same key or relative major/minor
        val diff = abs(a.camelot - b.camelot)
        val ring = min(diff, 12 - diff)
        return ring == 1 && a.minor == b.minor // neighbour on the Camelot wheel
    }

    companion object {
        private val NOTE = mapOf(
            "C" to 0, "B#" to 0, "C#" to 1, "DB" to 1, "D" to 2, "D#" to 3, "EB" to 3, "E" to 4, "FB" to 4,
            "F" to 5, "E#" to 5, "F#" to 6, "GB" to 6, "G" to 7, "G#" to 8, "AB" to 8, "A" to 9,
            "A#" to 10, "BB" to 10, "B" to 11, "CB" to 11
        )

        // Camelot numbers for major keys by pitch class, minor = relative major + 3 semitones.
        private val MAJOR_CAMELOT = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)

        /** Returns (camelot number 1..12, isMinor) or null if unreadable. */
        fun parseKey(raw: String?): Pair<Int, Boolean>? {
            val s = raw?.trim()?.uppercase()?.replace(" ", "") ?: return null
            if (s.isEmpty()) return null
            Regex("^(\\d{1,2})([AB])$").matchEntire(s)?.let {
                val n = it.groupValues[1].toInt()
                return if (n in 1..12) Pair(n, it.groupValues[2] == "A") else null
            }
            val m = Regex("^([A-G][#B]?)(M|MIN|MINOR)?$").matchEntire(s) ?: return null
            val pc = NOTE[m.groupValues[1]] ?: return null
            val minor = m.groupValues[2].isNotEmpty()
            val major = if (minor) (pc + 3) % 12 else pc
            return Pair(MAJOR_CAMELOT[major], minor)
        }
    }
}
