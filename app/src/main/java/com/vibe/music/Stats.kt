package com.vibe.music

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * What VIBE remembers about listening, so a yearly recap can exist.
 *
 * Shape on disk (filesDir/stats.json): one bucket per calendar day, holding total milliseconds, the number of
 * plays, and per track / artist / album counters. That keeps the file small (a day is a few hundred bytes) while
 * letting any period be computed from it, and it survives restarts.
 *
 * Writes are cheap and off the render path: [tick] only adds to memory, and the file is written at most every
 * 15 seconds of listening, plus on pause/stop and when the process goes away.
 */
object Stats {
    private const val FILE = "stats.json"
    private const val MIN_PLAY_MS = 25_000L   // a play counts after 25 s of listening
    private var ctx: Context? = null
    private val lock = Object()
    private var data: JSONObject = JSONObject()
    private var dirty = false
    private var lastFlush = 0L
    private var curId = ""
    private var curMs = 0L
    private var curTitle = ""
    private var curArtist = ""
    private var curAlbum = ""
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vibe-stats").also { it.isDaemon = true } }

    fun init(c: Context) {
        if (ctx != null) return
        ctx = c.applicationContext
        data = try {
            val f = File(c.filesDir, FILE)
            if (f.exists()) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
        } catch (_: Throwable) {
            JSONObject()
        }
    }

    private fun dayKey(now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))

    private fun bucket(key: String): JSONObject {
        val d = data.optJSONObject("days") ?: JSONObject().also { data.put("days", it) }
        return d.optJSONObject(key) ?: JSONObject().also {
            it.put("ms", 0L)
            it.put("plays", 0)
            it.put("tracks", JSONObject())
            it.put("artists", JSONObject())
            it.put("albums", JSONObject())
            d.put(key, it)
        }
    }

    /** Called while audio is really playing. [deltaMs] is the elapsed wall time since the last call. */
    fun tick(id: String, title: String, artist: String, album: String, deltaMs: Long) {
        if (id.isEmpty() || deltaMs <= 0) return
        synchronized(lock) {
            if (id != curId) {
                curId = id
                curMs = 0
                curTitle = title
                curArtist = artist
                curAlbum = album
            }
            curMs += deltaMs
            val b = bucket(dayKey())
            b.put("ms", b.optLong("ms") + deltaMs)
            addTo(b.optJSONObject("tracks"), id, deltaMs)
            if (artist.isNotBlank()) addTo(b.optJSONObject("artists"), artist, deltaMs)
            if (album.isNotBlank()) addTo(b.optJSONObject("albums"), album, deltaMs)
            // Remember what the ids mean, so the recap can name them even if the library changes.
            val meta = data.optJSONObject("meta") ?: JSONObject().also { data.put("meta", it) }
            if (!meta.has(id)) {
                meta.put(
                    id,
                    JSONObject().put("t", title).put("a", artist).put("al", album)
                )
            }
            dirty = true
            val now = System.currentTimeMillis()
            if (now - lastFlush > 15_000) {
                lastFlush = now
                flushLocked()
            }
        }
    }

    private fun addTo(o: JSONObject?, key: String, ms: Long) {
        if (o == null || key.isEmpty()) return
        val e = o.optJSONObject(key) ?: JSONObject().also { it.put("ms", 0L).put("n", 0); o.put(key, it) }
        e.put("ms", e.optLong("ms") + ms)
    }

    /** Called when a track ends, is skipped or is paused: a play is counted once it was really listened to. */
    fun endTrack() {
        synchronized(lock) {
            if (curId.isEmpty()) return
            if (curMs >= MIN_PLAY_MS) {
                val b = bucket(dayKey())
                b.put("plays", b.optInt("plays") + 1)
                val t = b.optJSONObject("tracks")?.optJSONObject(curId)
                t?.put("n", t.optInt("n") + 1)
                if (curArtist.isNotBlank()) {
                    val a = b.optJSONObject("artists")?.optJSONObject(curArtist)
                    a?.put("n", a.optInt("n") + 1)
                }
                if (curAlbum.isNotBlank()) {
                    val al = b.optJSONObject("albums")?.optJSONObject(curAlbum)
                    al?.put("n", al.optInt("n") + 1)
                }
                dirty = true
            }
            curId = ""
            curMs = 0
            flushLocked()
        }
    }

    fun flush() {
        synchronized(lock) { flushLocked() }
    }

    private fun flushLocked() {
        if (!dirty) return
        val c = ctx ?: return
        val text = data.toString()
        dirty = false
        try {
            io.execute {
                try {
                    File(c.filesDir, FILE).writeText(text, Charsets.UTF_8)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- recap

    private fun yearDays(year: Int): List<Pair<String, JSONObject>> {
        val days = data.optJSONObject("days") ?: return emptyList()
        val out = ArrayList<Pair<String, JSONObject>>()
        val keys = days.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.startsWith("$year-")) days.optJSONObject(k)?.let { out.add(Pair(k, it)) }
        }
        out.sortBy { it.first }
        return out
    }

    private fun top(o: JSONObject?, byPlays: Boolean): Pair<String, Long> {
        if (o == null) return Pair("", 0L)
        var best = ""
        var bestV = -1L
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val e = o.optJSONObject(k) ?: continue
            val v = if (byPlays) e.optLong("n") else e.optLong("ms")
            if (v > bestV) {
                bestV = v
                best = k
            }
        }
        return Pair(best, if (bestV < 0) 0 else bestV)
    }

    /**
     * Everything the recap needs for one calendar year, as JSON. Empty (total 0) when nothing was recorded.
     */
    fun yearJson(year: Int): JSONObject {
        val days = yearDays(year)
        var totalMs = 0L
        var plays = 0
        var busiestDay = ""
        var busiestMs = 0L
        val monthMs = LongArray(12)
        val tracks = JSONObject()
        val artists = JSONObject()
        val albums = JSONObject()
        for ((key, b) in days) {
            val ms = b.optLong("ms")
            totalMs += ms
            plays += b.optInt("plays")
            if (ms > busiestMs) {
                busiestMs = ms
                busiestDay = key
            }
            val m = key.substring(5, 7).toIntOrNull() ?: 0
            if (m in 1..12) monthMs[m - 1] += ms
            mergeInto(tracks, b.optJSONObject("tracks"))
            mergeInto(artists, b.optJSONObject("artists"))
            mergeInto(albums, b.optJSONObject("albums"))
        }
        // Longest run of consecutive days with any listening.
        var streak = 0
        var run = 0
        var prev = ""
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for ((key, b) in days) {
            if (b.optLong("ms") <= 0) continue
            if (prev.isEmpty()) run = 1
            else {
                val d0 = fmt.parse(prev)
                val d1 = fmt.parse(key)
                val gap = if (d0 != null && d1 != null) ((d1.time - d0.time) / 86_400_000L) else 99
                run = if (gap == 1L) run + 1 else 1
            }
            if (run > streak) streak = run
            prev = key
        }

        val (topTrackId, _) = top(tracks, false)
        val (topArtist, _) = top(artists, false)
        val (topAlbum, _) = top(albums, false)
        val meta = data.optJSONObject("meta")
        val tm = meta?.optJSONObject(topTrackId)
        val out = JSONObject()
        out.put("year", year)
        out.put("minutes", totalMs / 60_000L)
        out.put("ms", totalMs)
        out.put("plays", plays)
        out.put("days", days.count { it.second.optLong("ms") > 0 })
        out.put("streak", streak)
        out.put("busiestDay", busiestDay)
        out.put("busiestMs", busiestMs)
        out.put("topSong", tm?.optString("t") ?: "")
        out.put("topSongArtist", tm?.optString("a") ?: "")
        out.put("topSongId", topTrackId)
        out.put("topArtist", topArtist)
        out.put("topAlbum", topAlbum)
        val arr = org.json.JSONArray()
        for (i in 0 until 12) arr.put(monthMs[i] / 60_000L)
        out.put("months", arr)
        // "your year in one number": minutes per day listened, rounded, is honest and easy to explain.
        val perDay = if (plays > 0) (totalMs / 60_000L) / maxOf(1, plays) else 0L
        out.put("perPlayMinutes", perDay)
        return out
    }

    private fun mergeInto(dst: JSONObject, src: JSONObject?) {
        if (src == null) return
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val e = src.optJSONObject(k) ?: continue
            val d = dst.optJSONObject(k) ?: JSONObject().also { it.put("ms", 0L).put("n", 0); dst.put(k, it) }
            d.put("ms", d.optLong("ms") + e.optLong("ms"))
            d.put("n", d.optInt("n") + e.optInt("n"))
        }
    }

    /** Which years have any listening at all, newest first. */
    fun years(): List<Int> {
        val days = data.optJSONObject("days") ?: return emptyList()
        val set = HashSet<Int>()
        val keys = days.keys()
        while (keys.hasNext()) {
            keys.next().substring(0, 4).toIntOrNull()?.let { set.add(it) }
        }
        return set.sortedDescending()
    }
}
