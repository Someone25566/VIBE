package com.vibe.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Lyrics from the internet, from LRCLIB (https://lrclib.net) - a free, open lyrics database with no API key
 * and no account. It answers with plain lyrics and, for many tracks, LRC timings.
 *
 * Everything here runs on one background thread, never on the player's thread: a slow or dead network can only
 * ever delay a lyric panel, never playback. Results are cached per track (title + artist + length) as small JSON
 * files in the app's private storage, so a song keeps its lyrics offline afterwards.
 *
 * Answers are honest about what happened: ok (lyrics), none (the database has nothing), instrumental,
 * offline (no connection) and error (the service answered with something unusable).
 */
object LyricsNet {
    private const val BASE = "https://lrclib.net/api"
    private const val UA = "VIBE/2.7 (Android music player; https://lrclib.net)"

    // One worker, so a burst of track changes cannot pile up requests.
    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vibe-lyrics").also { it.isDaemon = true }
    }

    fun dir(c: Context): File = File(c.filesDir, "lyrics").apply { if (!exists()) mkdirs() }

    /** Stable cache name for a track: same title/artist/length always lands on the same file. */
    fun key(title: String, artist: String, durMs: Long): String {
        val raw = norm(title) + "|" + norm(artist) + "|" + (durMs / 1000L)
        val md = MessageDigest.getInstance("SHA-1")
        val h = md.digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in h) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun norm(s: String): String = s.lowercase().replace(Regex("\\s+"), " ").trim()

    fun cached(c: Context, key: String): JSONObject? {
        val f = File(dir(c), "$key.json")
        if (!f.exists()) return null
        return try {
            JSONObject(f.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun store(c: Context, key: String, o: JSONObject) {
        try {
            File(dir(c), "$key.json").writeText(o.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun clear(c: Context, key: String) {
        try {
            File(dir(c), "$key.json").delete()
        } catch (_: Exception) {
        }
    }

    /**
     * Fetch (or read the cache) for one track. [done] is called on the calling thread of the worker, so the
     * bridge posts it to the UI itself.
     */
    fun fetch(
        c: Context,
        id: String,
        title: String,
        artist: String,
        album: String,
        durMs: Long,
        done: (JSONObject) -> Unit
    ) {
        val k = key(title, artist, durMs)
        val hit = cached(c, k)
        if (hit != null) {
            hit.put("id", id)
            hit.put("cached", true)
            done(hit)
            return
        }
        try {
            pool.execute {
                val res = try {
                    lookup(title, artist, album, durMs)
                } catch (e: Exception) {
                    errorResult(e).put("diag", "ex=" + e.javaClass.simpleName + ":" + (e.message ?: ""))
                }
                res.put("id", id)
                res.put("cached", false)
                // Only real answers are cached: a network failure must be retried next time.
                if (res.optString("status") != "offline" && res.optString("status") != "error") store(c, k, res)
                done(res)
            }
        } catch (_: Exception) {
            // Executor shut down (activity gone): nothing to do.
        }
    }

    private fun errorResult(e: Exception): JSONObject {
        val offline = e is java.net.UnknownHostException || e is java.net.ConnectException ||
            e is java.net.SocketTimeoutException || e is java.io.IOException
        return JSONObject().apply {
            put("status", if (offline) "offline" else "error")
            put("err", e.javaClass.simpleName)
        }
    }

    private fun get(url: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            Pair(code, body)
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun q(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Exact lookup first (/get), then searches that fall back to the title alone. Every step is recorded so the
     *  panel can show what actually happened instead of a shrug. */
    private fun lookup(title: String, artist: String, album: String, durMs: Long): JSONObject {
        val durSec = (durMs / 1000L).toInt()
        val d = ArrayList<String>()
        d.add("q=" + title + " | a=" + artist + " | d=" + durSec)
        fun fin(o: JSONObject): JSONObject {
            o.put("diag", d.joinToString(" | "))
            return o
        }
        if (title.isBlank()) return fin(JSONObject().put("status", "none"))

        // 1. Exact record: same title, artist, album and length. Only worth asking when we know the artist.
        if (artist.isNotBlank()) {
            val exact = StringBuilder("$BASE/get?track_name=${q(title)}&artist_name=${q(artist)}")
            if (album.isNotBlank()) exact.append("&album_name=${q(album)}")
            if (durSec > 0) exact.append("&duration=$durSec")
            try {
                val (code, body) = get(exact.toString())
                d.add("get=" + code)
                if (code == 200) {
                    val o = try {
                        JSONObject(body)
                    } catch (_: Exception) {
                        null
                    }
                    if (o != null) return fin(fromRecord(o))
                }
            } catch (e: Exception) {
                d.add("get=" + e.javaClass.simpleName + ":" + (e.message ?: ""))
            }
        } else {
            d.add("get=skipped(no artist)")
        }

        // 2. Search, first by title + artist, then by the title on its own. Local files often have no artist
        // tag at all, or a tag that does not match the database, so the title-only pass is what saves them.
        val urls = ArrayList<String>()
        if (artist.isNotBlank()) urls.add("$BASE/search?track_name=${q(title)}&artist_name=${q(artist)}")
        urls.add("$BASE/search?q=${q(title)}")
        var exAny = ""
        for ((i, u) in urls.withIndex()) {
            val tag = if (urls.size > 1 && i == 0) "search1" else "search"
            try {
                val (code, body) = get(u)
                d.add(tag + "=" + code + "/" + body.length)
                if (code == 404) continue
                if (code != 200) continue
                val best = pickBest(body, title, artist, durSec)
                d.add("pick=" + (best?.optString("trackName") ?: "none"))
                if (best != null) return fin(fromRecord(best))
            } catch (e: Exception) {
                exAny = e.javaClass.simpleName + ":" + (e.message ?: "")
                d.add(tag + "=" + exAny)
            }
        }
        if (exAny.isNotBlank()) return fin(JSONObject().put("status", "error").put("err", exAny))

        // 3. Second source: plain lyrics (no timings) for tracks the timed database does not carry.
        if (artist.isNotBlank()) {
            try {
                val (c3, b3) = get("https://api.lyrics.ovh/v1/" + q(artist) + "/" + q(title))
                d.add("ovh=" + c3)
                if (c3 == 200) {
                    val txt = JSONObject(b3).optString("lyrics")
                    if (txt.isNotBlank()) {
                        return fin(
                            JSONObject().put("status", "ok").put("synced", false)
                                .put("text", txt.replace("\r", "").trim()).put("source", "lyricsovh")
                        )
                    }
                }
            } catch (e: Exception) {
                d.add("ovh=" + e.javaClass.simpleName)
            }
        }
        return fin(JSONObject().put("status", "none"))
    }

    /** Closest candidate in a /search answer: same title first, then artist, then length, synced before plain. */
    private fun pickBest(body: String, title: String, artist: String, durSec: Int): JSONObject? {
        val arr = try {
            JSONArray(body)
        } catch (_: Exception) {
            return null
        }
        var best: JSONObject? = null
        var bestScore = Double.MAX_VALUE
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            if (r.optString("plainLyrics").isBlank() && r.optString("syncedLyrics").isBlank() &&
                !r.optBoolean("instrumental", false)
            ) continue
            val rt = norm(r.optString("trackName"))
            val ra = norm(r.optString("artistName"))
            var score = 0.0
            if (rt != norm(title)) score += 3.0
            if (ra.isNotBlank() && artist.isNotBlank() && ra != norm(artist) && !ra.contains(norm(artist)) &&
                !norm(artist).contains(ra)
            ) score += 2.0
            val d = r.optDouble("duration", 0.0)
            if (durSec > 0 && d > 0) score += abs(d - durSec) / 10.0
            if (r.optString("syncedLyrics").isNotBlank()) score -= 0.5
            if (score < bestScore) {
                bestScore = score
                best = r
            }
        }
        return best
    }

    private fun fromRecord(o: JSONObject): JSONObject {
        val synced = o.optString("syncedLyrics")
        val plain = o.optString("plainLyrics")
        val out = JSONObject()
        out.put("source", "lrclib")
        out.put("track", o.optString("trackName"))
        out.put("artist", o.optString("artistName"))
        out.put("album", o.optString("albumName"))
        out.put("dur", o.optDouble("duration", 0.0))
        if (o.optBoolean("instrumental", false) && synced.isBlank() && plain.isBlank()) {
            out.put("status", "instrumental")
            return out
        }
        if (synced.isNotBlank()) {
            out.put("status", "ok")
            out.put("synced", true)
            out.put("text", synced)
        } else if (plain.isNotBlank()) {
            out.put("status", "ok")
            out.put("synced", false)
            out.put("text", plain)
        } else {
            out.put("status", "none")
        }
        return out
    }

    /** One plain request, straight to the answer: what the panel shows when the user taps "test the connection". */
    fun probe(done: (String) -> Unit) {
        try {
            pool.execute {
                val t0 = System.currentTimeMillis()
                val txt = try {
                    val (code, body) = get("$BASE/search?q=test&limit=1")
                    "http=" + code + " bytes=" + body.length + " ms=" + (System.currentTimeMillis() - t0)
                } catch (e: Exception) {
                    "ex=" + e.javaClass.simpleName + ":" + (e.message ?: "") +
                        " ms=" + (System.currentTimeMillis() - t0)
                }
                done(txt)
            }
        } catch (e: Exception) {
            done("pool=" + e.javaClass.simpleName)
        }
    }

    /** Removes every cached lyric file (Settings > Lyrics > clear cache). */
    fun clearAll(c: Context): Int {
        var n = 0
        try {
            dir(c).listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json")) {
                    if (f.delete()) n++
                }
            }
        } catch (_: Exception) {
        }
        return n
    }

    fun cacheSize(c: Context): Int {
        var n = 0
        try {
            dir(c).listFiles()?.forEach { if (it.isFile) n++ }
        } catch (_: Exception) {
        }
        return n
    }
}
