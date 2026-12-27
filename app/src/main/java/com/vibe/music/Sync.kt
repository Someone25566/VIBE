package com.vibe.music

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

class SyncClient(private val context: Context, private val emit: (JSONObject) -> Unit) {

    private class SyncException(val code: String) : Exception(code)

    private class Target(val host: String, val port: Int, val token: String)

    private class Item(val key: String, val name: String, val size: Long, val uri: Uri?)

    private class RemoteManifest(val mode: String, val items: List<Item>)

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun run(rawCode: String) {
        cancelled = false
        val target = parse(rawCode)
        if (target == null) {
            fail("code")
            return
        }
        try {
            phase("connecting")
            val manifest = fetchManifest(target)
            val remote = manifest.items
            context.getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putString("syncLast", rawCode.trim()).apply()
            phase("comparing")
            val local = localItems()
            val localKeys = HashSet<String>()
            for (s in local) localKeys.add(s.key)
            val remoteKeys = HashSet<String>()
            for (s in remote) remoteKeys.add(s.key)
            val down = remote.filter { it.key !in localKeys }
            val up = if (manifest.mode == "share") emptyList() else local.filter { it.key !in remoteKeys }
            val total = down.size + up.size
            var totalBytes = 0L
            for (s in down) totalBytes += s.size
            for (s in up) totalBytes += s.size
            var doneBytes = 0L
            var doneFiles = 0
            var lastEmit = 0L
            var downCount = 0
            var upCount = 0

            fun progress(current: String, force: Boolean) {
                val now = System.currentTimeMillis()
                if (!force && now - lastEmit < 250) return
                lastEmit = now
                val pct = if (totalBytes > 0) doneBytes * 100.0 / totalBytes else 0.0
                emit(
                    JSONObject()
                        .put("phase", "transfer")
                        .put("done", doneFiles)
                        .put("total", total)
                        .put("pct", pct)
                        .put("current", current)
                )
            }

            if (total > 0) progress("", true)
            for (item in down) {
                if (cancelled) throw SyncException("cancel")
                try {
                    download(target, item) { n ->
                        doneBytes += n
                        progress(item.name, false)
                    }
                    downCount++
                } catch (e: SyncException) {
                    if (e.code == "auth" || e.code == "cancel") throw e
                }
                doneFiles++
                progress(item.name, true)
            }
            for (item in up) {
                if (cancelled) throw SyncException("cancel")
                val uri = item.uri ?: continue
                try {
                    upload(target, item, uri) { n ->
                        doneBytes += n
                        progress(item.name, false)
                    }
                    upCount++
                } catch (e: SyncException) {
                    if (e.code == "auth" || e.code == "cancel") throw e
                }
                doneFiles++
                progress(item.name, true)
            }
            try {
                val c = http(target, "POST", "/done")
                try {
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(0)
                    c.outputStream.close()
                    c.responseCode
                } finally {
                    c.disconnect()
                }
            } catch (_: Exception) {
            }
            emit(JSONObject().put("phase", "done").put("down", downCount).put("up", upCount).put("total", total))
        } catch (e: SyncException) {
            if (e.code == "cancel") emit(JSONObject().put("phase", "idle")) else fail(e.code)
        } catch (e: IOException) {
            fail("conn")
        } catch (e: Exception) {
            fail("other")
        }
    }

    private fun phase(name: String) {
        emit(JSONObject().put("phase", name))
    }

    private fun fail(code: String) {
        emit(JSONObject().put("phase", "error").put("err", code))
    }

    private fun parse(raw: String): Target? {
        var s = raw.trim()
        if (s.lowercase().startsWith("vibe-sync:")) s = s.substring(10)
        s = s.uppercase().filter { it.isLetterOrDigit() }.replace('O', '0').replace('I', '1').replace('L', '1')
        if (s.length != 16) return null
        val bytes = ArrayList<Int>()
        var bits = 0
        var acc = 0
        for (ch in s) {
            val v = ALPHABET.indexOf(ch)
            if (v < 0) return null
            acc = (acc shl 5) or v
            bits += 5
            if (bits >= 8) {
                bytes.add((acc shr (bits - 8)) and 255)
                bits -= 8
            }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bytes.size != 10) return null
        val host = bytes[0].toString() + "." + bytes[1] + "." + bytes[2] + "." + bytes[3]
        val port = (bytes[4] shl 8) or bytes[5]
        val token = StringBuilder()
        for (i in 6..9) token.append(String.format("%02x", bytes[i]))
        return Target(host, port, token.toString())
    }

    private fun http(t: Target, method: String, path: String): HttpURLConnection {
        val c = URL("http://" + t.host + ":" + t.port + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 6000
        c.readTimeout = 30000
        c.setRequestProperty("X-Vibe-Token", t.token)
        return c
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 401 || code == 429) throw SyncException("auth")
        if (code !in 200..299) throw SyncException("other")
    }

    private fun fetchManifest(t: Target): RemoteManifest {
        val c = http(t, "GET", "/manifest")
        try {
            check(c)
            val text = c.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            val arr = root.getJSONArray("songs")
            val out = ArrayList<Item>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Item(o.getString("key"), o.getString("name"), o.optLong("size"), null))
            }
            return RemoteManifest(root.optString("mode"), out)
        } finally {
            c.disconnect()
        }
    }

    private fun localItems(): List<Item> {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) throw SyncException("perm")
        val arr = Library.scan(context)
        val out = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val kind = o.optString("kind")
            if (o.optBoolean("external") || (kind != "music" && kind != "podcasts")) continue
            val name = o.optString("name")
            val size = o.optLong("size")
            if (name.isEmpty() || size <= 0L) continue
            out.add(Item(keyFor(name, size), name, size, Uri.parse(o.getString("uri"))))
        }
        return out
    }

    private fun keyFor(name: String, size: Long): String = Pairing.keyFor(name, size)

    private fun mimeFor(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/x-wav"
            else -> "audio/ogg"
        }
    }

    private fun copy(input: InputStream, out: OutputStream, onBytes: (Long) -> Unit) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            if (cancelled) throw SyncException("cancel")
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            onBytes(n.toLong())
        }
        out.flush()
    }

    private fun download(t: Target, item: Item, onBytes: (Long) -> Unit) {
        val c = http(t, "GET", "/file/" + item.key)
        try {
            check(c)
            val resolver = context.contentResolver
            val values = ContentValues()
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, item.name)
            values.put(MediaStore.Audio.Media.MIME_TYPE, mimeFor(item.name))
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/VIBE")
            values.put(MediaStore.Audio.Media.IS_PENDING, 1)
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: throw SyncException("other")
            try {
                val out = resolver.openOutputStream(uri) ?: throw SyncException("other")
                out.use { o -> c.inputStream.use { i -> copy(i, o, onBytes) } }
                val done = ContentValues()
                done.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        } finally {
            c.disconnect()
        }
    }

    private fun upload(t: Target, item: Item, uri: Uri, onBytes: (Long) -> Unit) {
        val c = http(t, "PUT", "/file/" + item.key + "?name=" + URLEncoder.encode(item.name, "UTF-8"))
        try {
            c.doOutput = true
            c.setFixedLengthStreamingMode(item.size)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            val input = context.contentResolver.openInputStream(uri) ?: throw SyncException("other")
            input.use { i -> c.outputStream.use { o -> copy(i, o, onBytes) } }
            check(c)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    }
}
