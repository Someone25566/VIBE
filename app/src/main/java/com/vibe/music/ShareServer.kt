package com.vibe.music

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

object Pairing {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    fun encode(ip: String, port: Int, tokenHex: String): String {
        val bytes = ByteArray(10)
        val parts = ip.split(".")
        for (i in 0 until 4) bytes[i] = parts[i].toInt().toByte()
        bytes[4] = (port shr 8).toByte()
        bytes[5] = port.toByte()
        for (i in 0 until 4) bytes[6 + i] = tokenHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        val sb = StringBuilder()
        var bits = 0
        var acc = 0
        for (b in bytes) {
            acc = (acc shl 8) or (b.toInt() and 255)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(acc shr (bits - 5)) and 31])
                bits -= 5
            }
            acc = acc and ((1 shl bits) - 1)
        }
        return sb.toString().chunked(4).joinToString("-")
    }

    fun keyFor(name: String, size: Long): String {
        val md = MessageDigest.getInstance("SHA-1")
        val digest = md.digest((name.lowercase() + "|" + size).toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.substring(0, 16)
    }
}

class ShareServer(
    private val context: Context,
    private val items: List<Entry>,
    private val emit: (JSONObject) -> Unit
) {

    class Entry(val key: String, val name: String, val size: Long, val uri: Uri)

    private val token: String
    private val byKey = HashMap<String, Entry>()
    private val pool: ExecutorService = Executors.newCachedThreadPool()
    private val sent = AtomicInteger(0)
    private val failures = ArrayList<Long>()

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var phase = "waiting"

    @Volatile
    private var current = ""
    private var lastEmit = 0L

    init {
        val raw = ByteArray(4)
        SecureRandom().nextBytes(raw)
        val sb = StringBuilder()
        for (b in raw) sb.append(String.format("%02x", b))
        token = sb.toString()
        for (e in items) byKey[e.key] = e
    }

    fun start(): JSONObject {
        val ip = findIp() ?: return JSONObject().put("error", "network")
        val s = ServerSocket(0)
        server = s
        val port = s.localPort
        val thread = Thread { acceptLoop(s) }
        thread.isDaemon = true
        thread.start()
        val code = Pairing.encode(ip, port, token)
        return JSONObject()
            .put("code", code)
            .put("qr", qrDataUrl("vibe-sync:" + code))
            .put("ip", ip)
            .put("port", port)
            .put("name", Build.MODEL)
            .put("mode", "share")
            .put("count", items.size)
    }

    fun stop() {
        try {
            server?.close()
        } catch (_: IOException) {
        }
        server = null
        pool.shutdownNow()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            try {
                val c = s.accept()
                pool.execute { handle(c) }
            } catch (_: IOException) {
                break
            } catch (_: RejectedExecutionException) {
                break
            }
        }
    }

    private fun emitState(force: Boolean) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (!force && now - lastEmit < 250) return
            lastEmit = now
        }
        emit(
            JSONObject()
                .put("phase", phase)
                .put("sent", sent.get())
                .put("total", items.size)
                .put("current", current)
        )
    }

    private fun authorize(got: String?): Int {
        val now = System.currentTimeMillis()
        synchronized(failures) {
            failures.removeAll { now - it > 60000 }
            if (failures.size >= 8) return 429
            if (got != null && MessageDigest.isEqual(got.toByteArray(), token.toByteArray())) return 200
            failures.add(now)
            return 401
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 10) break
            if (b != 13) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun statusText(code: Int): String {
        return when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            else -> "Error"
        }
    }

    private fun json(out: OutputStream, code: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 " + code + " " + statusText(code) + "\r\nContent-Type: application/json\r\nContent-Length: " + bytes.size + "\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 20000
            val input = BufferedInputStream(c.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val out = c.getOutputStream()
            if (method == "GET" && path == "/ping") {
                json(out, 200, JSONObject().put("app", "vibe").put("v", 1))
                return
            }
            val status = authorize(headers["x-vibe-token"])
            if (status != 200) {
                json(out, status, JSONObject().put("error", if (status == 429) "locked" else "auth"))
                return
            }
            if (method == "GET" && path == "/manifest") {
                val songs = org.json.JSONArray()
                for (e in items) songs.put(JSONObject().put("key", e.key).put("name", e.name).put("size", e.size))
                phase = "connected"
                sent.set(0)
                current = ""
                emitState(true)
                json(out, 200, JSONObject().put("name", Build.MODEL).put("mode", "share").put("songs", songs))
            } else if (method == "GET" && path.startsWith("/file/")) {
                serveFile(out, path.substring(6))
            } else if (method == "POST" && path == "/done") {
                phase = "done"
                current = ""
                emitState(true)
                json(out, 200, JSONObject().put("ok", true))
            } else {
                json(out, 404, JSONObject().put("error", "route"))
            }
        } catch (_: Exception) {
        } finally {
            try {
                c.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun serveFile(out: OutputStream, key: String) {
        val entry = byKey[key]
        if (entry == null) {
            json(out, 404, JSONObject().put("error", "missing"))
            return
        }
        val input = context.contentResolver.openInputStream(entry.uri)
        if (input == null) {
            json(out, 404, JSONObject().put("error", "missing"))
            return
        }
        input.use { i ->
            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: " + entry.size + "\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
            phase = "transfer"
            current = entry.name
            emitState(false)
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
        sent.incrementAndGet()
        emitState(false)
    }

    private fun findIp(): String? {
        var best: String? = null
        var bestRank = 99
        val nets = NetworkInterface.getNetworkInterfaces() ?: return null
        for (n in java.util.Collections.list(nets)) {
            if (!n.isUp || n.isLoopback) continue
            val name = n.name.lowercase()
            if (name.startsWith("rmnet") || name.startsWith("tun") || name.startsWith("ccmni") || name.startsWith("dummy")) continue
            val rank = if (name.startsWith("wlan")) 0 else if (name.startsWith("ap") || name.startsWith("swlan")) 1 else if (name.startsWith("eth")) 2 else 3
            for (a in java.util.Collections.list(n.inetAddresses)) {
                if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                    val r = rank + (if (a.isSiteLocalAddress) 0 else 10)
                    if (r < bestRank) {
                        best = a.hostAddress
                        bestRank = r
                    }
                }
            }
        }
        return best
    }

    private fun qrDataUrl(text: String): String {
        val hints = HashMap<EncodeHintType, Any>()
        hints[EncodeHintType.MARGIN] = 1
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val w = m.width
        val h = m.height
        val sb = StringBuilder()
        sb.append("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 ").append(w).append(' ').append(h)
        sb.append("' shape-rendering='crispEdges'><rect width='").append(w).append("' height='").append(h).append("' fill='#fff'/><path fill='#000' d='")
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (m.get(x, y)) sb.append('M').append(x).append(',').append(y).append("h1v1h-1z")
            }
        }
        sb.append("'/></svg>")
        return "data:image/svg+xml;base64," + Base64.encodeToString(sb.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
}
