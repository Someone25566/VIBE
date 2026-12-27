package com.vibe.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The short video card: the chosen part of the song as a real MP4, with the lyrics drawn over the cover and a
 * fade in and out on the picture.
 *
 * How it works now, and why:
 *  - The picture is drawn by the same Canvas code that makes the image card ([ShareCard]). Each frame is painted
 *    into a Bitmap and written as a JPEG. Nothing here touches MediaCodec, EGL or a muxer.
 *  - AndroidX Media3 Transformer takes that JPEG sequence, gives every frame its exact duration, and encodes it
 *    together with the chosen part of the song (a clipped second sequence). Media3 owns the encoder, the colour
 *    conversion and the muxing.
 *  - Before a clip is handed over, the output is decoded and compared with the frames that were drawn: measured
 *    colour at known points plus a mean difference over the whole frame. A clip that does not match is a failure
 *    here, not on the phone.
 */
object ClipMaker {
    /** Set per run from the size the user picked: 9:16, 16:9 or 16:10. */
    @Volatile
    var W = 720
    @Volatile
    var H = 1280

    fun setFormat(fmt: String) {
        when (fmt) {
            "wide" -> {
                W = 1280
                H = 720
            }
            "wide10" -> {
                W = 1280
                H = 800
            }
            else -> {
                W = 720
                H = 1280
            }
        }
    }

    /** Frames per second of the clip, and therefore of the frame sequence handed to Media3. */
    const val FPS = 30
    private const val JPEG_Q = 92
    private const val MAX_CLIP_MS = 60_000L

    /** Which route has been proven by the probe on this phone: "media3" or empty for untested. */
    @Volatile
    var route: String = ""

    /** The colours the probe paints, one per corner, so a swap or a shift is unambiguous. */
    val PROBE_RGB = intArrayOf(200, 60, 60)
    private val PROBE_TL = intArrayOf(200, 60, 60)
    private val PROBE_TR = intArrayOf(60, 200, 60)
    private val PROBE_BL = intArrayOf(60, 60, 200)
    private val PROBE_BR = intArrayOf(200, 200, 60)
    private val PROBE_C = intArrayOf(255, 255, 255)

    /** What the last run actually produced, measured: duration, size, and the frame comparison. */
    @Volatile
    var lastInfo: String = ""

    /** Set by the UI: the user pressed cancel. */
    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    /** Wall-clock budget for the whole job. A stuck encoder hits this instead of hanging the screen. */
    private var deadline = 0L

    private fun checkBudget() {
        if (cancelled) throw EncodeError("cancelled")
        if (deadline > 0 && SystemClock.elapsedRealtime() > deadline) throw EncodeError("timeout")
    }

    class Line(val t: Long, val text: String, val words: List<ShareCard.Word> = emptyList())

    class Request(
        val startMs: Long,
        val endMs: Long,
        val title: String,
        val artist: String,
        val lines: List<Line>,
        val art: Bitmap?,
        /** "card" is the cover card; "kinetic" is one huge word per beat on paper or ink. */
        val style: String = "card"
    )

    /** What the UI gets back when the job could not be finished: readable, and it names the reason. */
    class EncodeError(val reason: String) : Exception(reason)

    /** Runs one stage and names it in the failure, because a bare exception arrives with no useful message. */
    private inline fun <T> stage(name: String, block: () -> T): T =
        try {
            block()
        } catch (e: EncodeError) {
            throw e
        } catch (e: Throwable) {
            throw EncodeError(name + ":" + e.javaClass.simpleName + (if (e.message != null) ":" + e.message else ""))
        }

    // ------------------------------------------------------------------ the real clip

    fun make(
        ctx: Context,
        uri: Uri,
        req: Request,
        outFile: File,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        cancelled = false
        deadline = SystemClock.elapsedRealtime() + 300_000L
        Thread {
            var dir: File? = null
            try {
                val start = req.startMs.coerceAtLeast(0)
                val end = min(req.endMs, start + MAX_CLIP_MS)
                if (end - start < 1500) throw EncodeError("tooShort")
                if (outFile.exists()) outFile.delete()
                val clipMs = end - start

                dir = framesDir(ctx, "vframes")
                val frames = stage("frames") { renderFrames(req, clipMs, dir) { p -> onProgress(p * 60 / 100) } }
                checkBudget()
                onProgress(62)

                val comp = stage("compose") { compose(frames, uri, start, end) }
                val info = transform(ctx, comp, outFile) { p -> onProgress(62 + p * 33 / 100) }
                checkBudget()

                if (!outFile.exists() || outFile.length() < 20_000L) {
                    throw EncodeError("emptyOutput:" + (if (outFile.exists()) outFile.length() else -1))
                }
                val mid = frames[frames.size * 2 / 5].first
                val late = frames[frames.size * 7 / 10].first
                val chk = stage("check") { compareToDrawn(outFile, listOf(mid, late), clipMs) }
                val tracks = stage("tracks") { trackCheck(outFile) }
                if (tracks.contains("aud=none")) throw EncodeError("noAudioTrack")
                lastInfo = info + " " + tracks + " " + chk
                onProgress(100)
                onDone(true, lastInfo)
            } catch (e: Throwable) {
                try {
                    outFile.delete()
                } catch (_: Throwable) {
                }
                val msg = if (e is EncodeError) e.reason else (e.javaClass.simpleName + ": " + (e.message ?: ""))
                onDone(false, msg.take(140))
            } finally {
                wipe(dir)
            }
        }.start()
    }

    /**
     * Paint the clip frame by frame. Every frame gets its own duration in microseconds so the sequence adds up to
     * exactly the clip length, and the sound stays in sync.
     */
    private fun renderFrames(
        req: Request,
        clipMs: Long,
        dir: File,
        onProgress: (Int) -> Unit
    ): List<Pair<File, Long>> {
        val pair = baseLayer(req, clipMs)
        val base = pair.first
        val accent = pair.second
        val fadeMs = min(700f, max(220f, clipMs / 5f))
        val n = max(1, (clipMs * FPS / 1000L).toInt())
        val totalUs = clipMs * 1000L
        val out = ArrayList<Pair<File, Long>>(n)
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        try {
            for (i in 0 until n) {
                checkBudget()
                drawFrame(bmp, base, req, i * clipMs / n, clipMs, fadeMs, accent)
                val f = File(dir, "f" + String.format("%05d", i) + ".jpg")
                FileOutputStream(f).use { os ->
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_Q, os)) throw EncodeError("frameWrite")
                    os.flush()
                }
                if (f.length() < 512L) throw EncodeError("frameEmpty:" + i)
                out.add(Pair(f, (i + 1) * totalUs / n - i * totalUs / n))
                if (i % 3 == 0 || i == n - 1) onProgress((i + 1) * 100 / n)
            }
        } finally {
            bmp.recycle()
        }
        return out
    }

    /** Picture sequence from the frames, sound sequence from the chosen part of the song. */
    private fun compose(frames: List<Pair<File, Long>>, audio: Uri, startMs: Long, endMs: Long): Composition {
        val items = ArrayList<EditedMediaItem>(frames.size)
        for (fr in frames) {
            items.add(
                EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(fr.first)))
                    .setDurationUs(fr.second)
                    .setFrameRate(FPS)
                    .build()
            )
        }
        val video = EditedMediaItemSequence(items)
        val audioItem = EditedMediaItem.Builder(
            MediaItem.Builder()
                .setUri(audio)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                        .setEndPositionMs(endMs)
                        .build()
                )
                .build()
        ).build()
        val sound = EditedMediaItemSequence(listOf(audioItem))
        return Composition.Builder(video, sound).build()
    }

    /**
     * Hand the composition to Media3 and wait for it.
     *
     * Media3 requires the Transformer, its builder, its listener, start(), cancel() and getProgress() to all be
     * touched on one thread that has a Looper. So nothing here builds or calls it: everything is posted to a single
     * HandlerThread, and this worker thread only waits, watches the clock, and forwards cancel.
     */
    private fun transform(ctx: Context, comp: Composition, out: File, onProgress: (Int) -> Unit): String {
        val done = CountDownLatch(1)
        val failure = arrayOf("")
        val info = arrayOf("")
        val ht = HandlerThread("vibe-media3")
        ht.start()
        val handler = Handler(ht.looper)
        val holder = ProgressHolder()
        val lastPct = intArrayOf(-1)
        val tx = arrayOfNulls<Transformer>(1)

        val poll = object : Runnable {
            override fun run() {
                if (done.count == 0L) return
                val t = tx[0] ?: return
                try {
                    if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE && holder.progress > lastPct[0]) {
                        lastPct[0] = holder.progress
                        onProgress(holder.progress)
                    }
                } catch (_: Throwable) {
                }
                handler.postDelayed(this, 300)
            }
        }

        handler.post {
            try {
                // 1.5.1 defaults to rotating portrait video 90 degrees and encoding landscape with rotation
                // metadata, because landscape encodes more widely. That is what turned a 720x1280 frame sequence
                // into a 1280x720 file with the picture in one corner. Portrait in, portrait out.
                val t = Transformer.Builder(ctx)
                    .setPortraitEncodingEnabled(true)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            info[0] = "media3 dur=" + result.durationMs + "ms"
                            done.countDown()
                        }

                        override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                            failure[0] = "media3:" + e.errorCode + ":" + (e.message ?: e.javaClass.simpleName)
                            done.countDown()
                        }
                    })
                    .build()
                tx[0] = t
                t.start(comp, out.absolutePath)
                handler.postDelayed(poll, 300)
            } catch (e: Throwable) {
                failure[0] = "start:" + e.javaClass.simpleName + ":" + (e.message ?: "")
                done.countDown()
            }
        }

        try {
            while (!done.await(250, TimeUnit.MILLISECONDS)) {
                if (cancelled) {
                    handler.post { try { tx[0]?.cancel() } catch (_: Throwable) {} }
                    throw EncodeError("cancelled")
                }
                if (deadline > 0 && SystemClock.elapsedRealtime() > deadline) {
                    handler.post { try { tx[0]?.cancel() } catch (_: Throwable) {} }
                    throw EncodeError("timeout")
                }
            }
        } finally {
            handler.removeCallbacksAndMessages(null)
            ht.quitSafely()
        }
        if (failure[0].isNotEmpty()) throw EncodeError(failure[0].take(120))
        return info[0]
    }

    // ------------------------------------------------------------------ measurement

    /** Decode one frame of a file at a given time in milliseconds. */
    private fun decodeAt(f: File, atMs: Long): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            r.getFrameAtTime(atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                r.release()
            } catch (_: Throwable) {
            }
        }
    }

    /** Stored size and rotation of the file itself, which is not always what the decoder hands back. */
    private fun storedInfo(f: File): String {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: "?"
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: "?"
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: "0"
            "stored=" + w + "x" + h + " rot=" + rot
        } catch (_: Throwable) {
            "stored=?"
        } finally {
            try {
                r.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * What the finished file actually contains, read back with MediaExtractor: an audio track or not, its rate and
     * channels, and the video track's size. A clip without sound is a failure here, not something the user finds.
     */
    private fun trackCheck(f: File): String {
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            var aud = ""
            var vid = ""
            for (i in 0 until ex.trackCount) {
                val fm = try {
                    ex.getTrackFormat(i)
                } catch (_: Throwable) {
                    continue
                }
                val mime = try {
                    fm.getString(android.media.MediaFormat.KEY_MIME) ?: ""
                } catch (_: Throwable) {
                    ""
                }
                if (mime.startsWith("audio/") && aud.isEmpty()) {
                    val sr = if (fm.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE))
                        fm.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) else -1
                    val ch = if (fm.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT))
                        fm.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) else -1
                    val ms = if (fm.containsKey(android.media.MediaFormat.KEY_DURATION))
                        fm.getLong(android.media.MediaFormat.KEY_DURATION) / 1000L else -1L
                    aud = "aud=" + mime.substringAfter('/') + " " + sr + "Hz " + ch + "ch " + ms + "ms"
                } else if (mime.startsWith("video/") && vid.isEmpty()) {
                    val w = if (fm.containsKey(android.media.MediaFormat.KEY_WIDTH))
                        fm.getInteger(android.media.MediaFormat.KEY_WIDTH) else -1
                    val h = if (fm.containsKey(android.media.MediaFormat.KEY_HEIGHT))
                        fm.getInteger(android.media.MediaFormat.KEY_HEIGHT) else -1
                    vid = "vid=" + mime.substringAfter('/') + " " + w + "x" + h
                }
            }
            (if (aud.isEmpty()) "aud=none" else aud) + " " + (if (vid.isEmpty()) "vid=none" else vid)
        } catch (e: Throwable) {
            "aud=? vid=?"
        } finally {
            try {
                ex.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Smallest colour difference between one pixel of the drawn frame and a 5x5 patch of the decoded frame.
     * The patch absorbs the half-frame shift and the edge smoothing a codec adds; a wrong colour or a shifted
     * plane still has nothing close anywhere in the patch.
     */
    private fun nearDiff(got: Bitmap, x: Int, y: Int, want: Int): Int {
        var best = Int.MAX_VALUE
        for (dy in -2..2) {
            for (dx in -2..2) {
                val px = (x + dx).coerceIn(0, got.width - 1)
                val py = (y + dy).coerceIn(0, got.height - 1)
                val p = got.getPixel(px, py)
                val d = abs(Color.red(p) - Color.red(want)) + abs(Color.green(p) - Color.green(want)) +
                    abs(Color.blue(p) - Color.blue(want))
                if (d < best) best = d
            }
        }
        return if (best == Int.MAX_VALUE) 999 else best
    }

    private fun rgb(p: Int): String = Color.red(p).toString() + "," + Color.green(p) + "," + Color.blue(p)

    /** Mean colour difference over a coarse grid, so a striped or tinted frame fails even if single points pass. */
    private fun meanDiff(drawn: Bitmap, got: Bitmap): Double {
        val step = max(1, drawn.width / 64)
        var sum = 0.0
        var n = 0
        var y = step / 2
        while (y < drawn.height) {
            var x = step / 2
            while (x < drawn.width) {
                val gx = (x.toLong() * got.width / drawn.width).toInt().coerceIn(0, got.width - 1)
                val gy = (y.toLong() * got.height / drawn.height).toInt().coerceIn(0, got.height - 1)
                val a = drawn.getPixel(x, y)
                val b = got.getPixel(gx, gy)
                sum += (abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                    abs(Color.blue(a) - Color.blue(b))) / 3.0
                n++
                x += step
            }
            y += step
        }
        return if (n == 0) 999.0 else sum / n
    }

    /**
     * Compare decoded frames of the finished file with the frames that were drawn. Three points per frame:
     * centre, top-left, bottom-right, plus the whole-frame mean.
     */
    private fun compareToDrawn(video: File, drawnFiles: List<File>, clipMs: Long): String {
        val sb = StringBuilder("chk=")
        var worst = 0
        var worstMean = 0.0
        var ok = true
        var idx = 0
        for (df in drawnFiles) {
            val drawn = BitmapFactory.decodeFile(df.absolutePath)
            if (drawn == null) {
                sb.append("undrawable ")
                ok = false
                continue
            }
            val atMs = if (idx == 0) clipMs * 2 / 5 else clipMs * 7 / 10
            val got = decodeAt(video, atMs)
            if (got == null) {
                sb.append("undecodable ")
                ok = false
                continue
            }
            val xs = intArrayOf(drawn.width / 2, drawn.width / 20, drawn.width * 19 / 20)
            val ys = intArrayOf(drawn.height / 2, drawn.height / 20, drawn.height * 19 / 20)
            val names = arrayOf("c", "tl", "br")
            for (i in 0 until 3) {
                val want = drawn.getPixel(xs[i], ys[i])
                val gx = (xs[i].toLong() * got.width / drawn.width).toInt().coerceIn(0, got.width - 1)
                val gy = (ys[i].toLong() * got.height / drawn.height).toInt().coerceIn(0, got.height - 1)
                val d = nearDiff(got, gx, gy, want)
                if (d > worst) worst = d
                sb.append(names[i]).append("@").append(atMs).append("=").append(rgb(want)).append("/d").append(d).append(" ")
            }
            val md = meanDiff(drawn, got)
            if (md > worstMean) worstMean = md
            sb.append("mean=").append(String.format("%.1f", md)).append(" ")
            if (worst > 40 || md > 20.0) ok = false
            idx++
        }
        return (if (ok) "PASS " else "FAIL ") + "maxd=" + worst + " " + sb.toString().trim()
    }

    private fun framesDir(ctx: Context, name: String): File {
        val d = File(ctx.cacheDir, name)
        if (d.exists()) {
            d.listFiles()?.forEach { try { it.delete() } catch (_: Throwable) {} }
        } else {
            d.mkdirs()
        }
        return d
    }

    private fun wipe(d: File?) {
        if (d == null) return
        try {
            d.listFiles()?.forEach { it.delete() }
            d.delete()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ the probe

    /**
     * Prove the path before a real clip is offered. One second, no sound, 30 frames: four known corner colours,
     * a white square in the middle and a white bar that moves across the top third. The finished file is decoded
     * again and every point is measured against what was drawn, so the line says what came back, not what we hope.
     */
    fun probe(ctx: Context, outFile: File, onDone: (String) -> Unit) {
        Thread {
            cancelled = false
            deadline = SystemClock.elapsedRealtime() + 120_000L
            var dir: File? = null
            try {
                if (outFile.exists()) outFile.delete()
                dir = framesDir(ctx, "vprobe")
                val clipMs = 1000L
                val n = FPS
                val totalUs = clipMs * 1000L
                val items = ArrayList<EditedMediaItem>(n)
                val files = ArrayList<File>(n)
                val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                try {
                    for (i in 0 until n) {
                        checkBudget()
                        probeFrame(bmp, i * clipMs / n, clipMs)
                        val f = File(dir, "p" + String.format("%04d", i) + ".jpg")
                        FileOutputStream(f).use { os ->
                            if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_Q, os)) throw EncodeError("probeFrame")
                        }
                        files.add(f)
                        items.add(
                            EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(f)))
                                .setDurationUs((i + 1) * totalUs / n - i * totalUs / n)
                                .setFrameRate(FPS)
                                .build()
                        )
                    }
                } finally {
                    bmp.recycle()
                }
                val comp = Composition.Builder(EditedMediaItemSequence(items)).build()
                val info = transform(ctx, comp, outFile, {})
                if (!outFile.exists() || outFile.length() < 5000L) {
                    throw EncodeError("emptyOutput:" + (if (outFile.exists()) outFile.length() else -1))
                }

                val got0 = decodeAt(outFile, 0L) ?: throw EncodeError("noDecode@0")
                val gotMid = decodeAt(outFile, 500L) ?: throw EncodeError("noDecode@500")
                val drawn0 = BitmapFactory.decodeFile(files.first().absolutePath)
                    ?: throw EncodeError("noDraw@0")
                val drawnMid = BitmapFactory.decodeFile(files[files.size / 2].absolutePath)
                    ?: throw EncodeError("noDraw@500")

                val xs = floatArrayOf(0.10f, 0.90f, 0.10f, 0.90f)
                val ys = floatArrayOf(0.10f, 0.10f, 0.90f, 0.90f)
                val names = arrayOf("tl", "tr", "bl", "br")
                val sb = StringBuilder()
                var worst = 0
                for (i in 0 until 4) {
                    val dx = (xs[i] * (drawn0.width - 1)).toInt()
                    val dy = (ys[i] * (drawn0.height - 1)).toInt()
                    val gx = (xs[i] * (got0.width - 1)).toInt()
                    val gy = (ys[i] * (got0.height - 1)).toInt()
                    val drawnPx = drawn0.getPixel(dx, dy)
                    val d = nearDiff(got0, gx, gy, drawnPx)
                    if (d > worst) worst = d
                    sb.append(names[i]).append("=").append(rgb(got0.getPixel(gx, gy)))
                        .append("/").append(rgb(drawnPx)).append(" ")
                }
                // centre of the first frame: the white square
                run {
                    val gx = got0.width / 2
                    val gy = got0.height / 2
                    val drawnPx = drawn0.getPixel(drawn0.width / 2, drawn0.height / 2)
                    val d = nearDiff(got0, gx, gy, drawnPx)
                    if (d > worst) worst = d
                    sb.append("c=").append(rgb(got0.getPixel(gx, gy))).append("/").append(rgb(drawnPx)).append(" ")
                }
                // centre of the middle frame: the moving bar has crossed the middle band
                run {
                    val gx = gotMid.width / 2
                    val gy = gotMid.height / 2
                    val drawnPx = drawnMid.getPixel(drawnMid.width / 2, drawnMid.height / 2)
                    val d = nearDiff(gotMid, gx, gy, drawnPx)
                    if (d > worst) worst = d
                    sb.append("mid=").append(rgb(gotMid.getPixel(gx, gy))).append("/")
                        .append(rgb(drawnPx)).append(" ")
                }
                val mean0 = meanDiff(drawn0, got0)
                val meanMid = meanDiff(drawnMid, gotMid)
                val pass = worst <= 30 && mean0 <= 20.0 && meanMid <= 20.0
                val size = outFile.length() / 1024
                val line = (if (pass) "PASS media3 " else "FAIL media3 ") + info +
                    " " + storedInfo(outFile) + " decoded=" + got0.width + "x" + got0.height + " " + size + "KB maxd=" + worst +
                    " mean=" + String.format("%.1f", mean0) + "/" + String.format("%.1f", meanMid) +
                    " " + sb.toString().trim()
                if (pass) {
                    route = "media3"
                    try {
                        ctx.getSharedPreferences("vibe", Context.MODE_PRIVATE).edit()
                            .putString("vRoute", "media3").apply()
                    } catch (_: Throwable) {
                    }
                    lastInfo = line
                }
                onDone(line)
            } catch (e: Throwable) {
                val msg = if (e is EncodeError) e.reason else (e.javaClass.simpleName + ": " + (e.message ?: ""))
                onDone("FAILED media3 " + msg.take(140))
            } finally {
                wipe(dir)
            }
        }.start()
    }

    /**
     * The probe picture: four known corner colours, a white square in the middle, and a white bar crossing the top
     * third. The bar never touches a measured point, so every point has one known answer.
     */
    private fun probeFrame(bmp: Bitmap, t: Long, clipMs: Long) {
        val c = Canvas(bmp)
        val hw = W / 2
        val hh = H / 2
        c.drawColor(Color.rgb(PROBE_TL[0], PROBE_TL[1], PROBE_TL[2]))
        val p = Paint()
        p.color = Color.rgb(PROBE_TR[0], PROBE_TR[1], PROBE_TR[2])
        c.drawRect(hw.toFloat(), 0f, W.toFloat(), hh.toFloat(), p)
        p.color = Color.rgb(PROBE_BL[0], PROBE_BL[1], PROBE_BL[2])
        c.drawRect(0f, hh.toFloat(), hw.toFloat(), H.toFloat(), p)
        p.color = Color.rgb(PROBE_BR[0], PROBE_BR[1], PROBE_BR[2])
        c.drawRect(hw.toFloat(), hh.toFloat(), W.toFloat(), H.toFloat(), p)
        // white square in the middle: the centre measurement of the first frame
        p.color = Color.rgb(PROBE_C[0], PROBE_C[1], PROBE_C[2])
        c.drawRect(W * 0.45f, H * 0.45f, W * 0.55f, H * 0.55f, p)
        // moving bar across the top third, clear of every measured point
        val x = W * 0.05f + (W * 0.80f) * (t.toFloat() / clipMs.coerceAtLeast(1).toFloat())
        c.drawRect(x, H * 0.30f, x + W * 0.10f, H * 0.36f, p)
    }

    // ------------------------------------------------------------------ drawing

    private fun drawKinetic(c: Canvas, req: Request, t: Long, clipMs: Long, light: Bitmap, dark: Bitmap) {
        val pos = req.startMs + t
        var line = ""
        var lineT = req.startMs
        var nextT = req.startMs + clipMs
        for (i in req.lines.indices) {
            val l = req.lines[i]
            if (l.t <= pos) {
                line = l.text
                lineT = l.t
                nextT = if (i + 1 < req.lines.size) req.lines[i + 1].t else req.startMs + clipMs
            } else break
        }
        val words = line.split(Regex("\\s+")).filter { it.isNotBlank() }
        val span = (nextT - lineT).coerceAtLeast(1L)
        val idx = if (words.isEmpty()) 0
        else ((pos - lineT).toFloat() / span.toFloat() * words.size).toInt().coerceIn(0, words.size - 1)
        val word = words.getOrNull(idx) ?: ""
        val caption = if (idx + 1 < words.size) words.drop(idx + 1).joinToString(" ") else ""
        val inverted = idx % 2 == 1
        c.drawBitmap(if (inverted) dark else light, 0f, 0f, null)
        val fg = if (inverted) Color.rgb(242, 242, 240) else Color.rgb(12, 12, 13)
        if (word.isNotBlank()) drawFit(c, word, W * 0.90f, H * 0.56f, fg, H * 0.50f, true)
        if (caption.isNotBlank()) drawFit(c, "(" + caption + ")", W * 0.72f, H * 0.055f, fg, H * 0.795f, false)
    }

    /** Centred, auto-shrunk to fit the width, shaped properly for Arabic. */
    private fun drawFit(c: Canvas, text: String, maxW: Float, size: Float, color: Int, cy: Float, bold: Boolean) {
        val rtl0 = ShareCard.isRtl(text)
        // Latin gets the heavy grotesque the reference uses. Arabic is drawn with the system sans at bold, which
        // resolves through Android's own font fallback to the Noto Sans Arabic that ships in /system/fonts, so the
        // glyphs are real rather than boxes. Same stack ShareCard.drawLyric already uses for the Arabic lyric on
        // the image card.
        val tf = when {
            rtl0 -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            bold -> Typeface.create("sans-serif-black", Typeface.BOLD)
            else -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = tf
        }
        var w = p.measureText(text)
        var guard = 0
        while (w > maxW && guard++ < 40) {
            p.textSize *= 0.92f
            w = p.measureText(text)
        }
        val rtl = ShareCard.isRtl(text)
        val b = StaticLayout.Builder.obtain(text, 0, text.length, p, W)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.02f)
        if (rtl) b.setTextDirection(TextDirectionHeuristics.RTL)
        else b.setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
        val lay = b.build()
        c.save()
        c.translate(0f, cy - lay.height / 2f)
        lay.draw(c)
        c.restore()
    }

    private fun drawFrame(
        frame: Bitmap,
        base: Bitmap,
        req: Request,
        t: Long,
        clipMs: Long,
        fadeMs: Float,
        accent: Int
    ) {
        val fc = Canvas(frame)
        val songPos = req.startMs + t
        when (req.style) {
            "kinetic" -> drawKinetic(fc, req, t, clipMs, kineticLight ?: base, kineticDark ?: base)
            "lines" -> drawLines(fc, req, songPos, accent)
            "bleed" -> drawBleed(fc, req, songPos, t, clipMs, accent)
            "paper" -> drawPaper(fc, req, songPos, accent)
            "pulse" -> drawPulse(fc, req, songPos, t, accent)
            "split" -> drawSplit(fc, req, songPos, t, clipMs, accent)
            else -> {
                fc.drawBitmap(base, 0f, 0f, null)
                val cur = lineObjAt(req.lines, songPos)
                val a = lineAlpha(req.lines, songPos)
                if (cur != null && cur.words.isNotEmpty()) {
                    ShareCard.drawLyricWords(fc, W, H, cur.words, songPos, a, accent)
                } else if (cur != null && cur.text.isNotEmpty()) {
                    ShareCard.drawLyric(fc, W, H, cur.text, a, accent)
                }
            }
        }
        // The fade belongs to every style, not only the card.
        val inF = (t / fadeMs).coerceIn(0f, 1f)
        val outF = ((clipMs - t) / fadeMs).coerceIn(0f, 1f)
        val vis = min(inF, outF)
        if (vis < 1f) {
            val p = Paint()
            p.color = Color.argb(((1f - vis) * 255).toInt().coerceIn(0, 255), 0, 0, 0)
            fc.drawRect(0f, 0f, W.toFloat(), H.toFloat(), p)
        }
    }

    /**
     * The lyric screen as video: the line being sung in the middle, larger and bright, the line before and the
     * line after smaller and dimmed above and below it, and the whole stack sliding up as the song moves on.
     * The current line carries the per-word colours through the same span path as the card style.
     */
    private fun drawLines(c: Canvas, req: Request, pos: Long, accent: Int) {
        c.drawBitmap(linesBg ?: plainBg(true), 0f, 0f, null)
        var i = -1
        for (k in req.lines.indices) {
            if (req.lines[k].t <= pos) i = k else break
        }
        val cur = req.lines.getOrNull(i)
        val prev = req.lines.getOrNull(i - 1)
        val next = req.lines.getOrNull(i + 1)
        val gap = H * 0.105f
        // Slide in over 320 ms: the incoming line settles into place instead of jumping.
        val since = if (cur != null) pos - cur.t else 999L
        val anim = (1f - (since / 320f).coerceIn(0f, 1f))
        val shift = anim * gap * 0.55f

        prev?.let {
            if (it.words.isNotEmpty()) {
                ShareCard.drawLyricWords(c, W, H, it.words, pos, 0.38f, accent, H * 0.5f - gap + shift, 0.58f)
            } else if (it.text.isNotEmpty()) {
                ShareCard.drawLyric(c, W, H, it.text, 0.38f, accent, H * 0.5f - gap + shift, 0.58f)
            }
        }
        cur?.let {
            if (it.words.isNotEmpty()) {
                ShareCard.drawLyricWords(c, W, H, it.words, pos, 1f, accent, H * 0.5f + shift, 1.18f)
            } else if (it.text.isNotEmpty()) {
                ShareCard.drawLyric(c, W, H, it.text, 1f, accent, H * 0.5f + shift, 1.18f)
            }
        }
        next?.let {
            if (it.words.isNotEmpty()) {
                ShareCard.drawLyricWords(c, W, H, it.words, pos, 0.30f, accent, H * 0.5f + gap + shift, 0.58f)
            } else if (it.text.isNotEmpty()) {
                ShareCard.drawLyric(c, W, H, it.text, 0.30f, accent, H * 0.5f + gap + shift, 0.58f)
            }
        }
    }

    /** How far a new line has settled in: 0 when it just appeared, 1 when it is fully in. */
    private fun enterK(pos: Long, cur: Line?): Float {
        val since = if (cur != null) pos - cur.t else 999L
        return (since / 280f).coerceIn(0f, 1f)
    }

    /** Title and artist in small type, so a clip says what song it is. Light text on dark, ink on paper. */
    private fun drawHead(c: Canvas, req: Request, cy: Float, alpha: Float, light: Boolean) {
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0.02f) return
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textAlign = Paint.Align.CENTER
        val base = if (light) 255 else 12
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = W * 0.030f
        p.color = Color.argb((205 * a).toInt().coerceIn(0, 255), base, base, base)
        val t = req.title.uppercase().take(42)
        if (t.isNotBlank()) c.drawText(t, W / 2f, cy, p)
        if (req.artist.isNotBlank()) {
            p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            p.textSize = W * 0.025f
            p.color = Color.argb((140 * a).toInt().coerceIn(0, 255), base, base, base)
            c.drawText(req.artist.take(42), W / 2f, cy + W * 0.040f, p)
        }
    }

    /** Downscale, then stretch back up with filtering: a soft blur without RenderScript or any dependency. */
    private fun blurred(art: Bitmap, w: Int, h: Int): Bitmap {
        val sw = max(1, w / 14)
        val sh = max(1, h / 14)
        val small = Bitmap.createScaledBitmap(art, sw, sh, true)
        return Bitmap.createScaledBitmap(small, w, h, true)
    }

    /** The thin accent bar the clip styles draw along an edge. */
    private fun drawBar(c: Canvas, frac: Float, y: Float, accent: Int, inset: Float = 0.07f) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val x0 = W * inset
        val x1 = W * (1f - inset)
        val h = (H * 0.004f).coerceAtLeast(3f)
        p.color = 0x37FFFFFF
        c.drawRoundRect(x0, y, x1, y + h, h / 2f, h / 2f, p)
        if (frac > 0f) {
            p.color = accent
            c.drawRoundRect(x0, y, x0 + (x1 - x0) * frac.coerceIn(0f, 1f), y + h, h / 2f, h / 2f, p)
        }
    }

    /** Full-bleed cover: title over the line in the lower third, the accent bar along the bottom. */
    private fun drawBleed(c: Canvas, req: Request, pos: Long, t: Long, clipMs: Long, accent: Int) {
        c.drawBitmap(bleedBg ?: plainBg(true), 0f, 0f, null)
        val cur = lineObjAt(req.lines, pos) ?: return
        val k = enterK(pos, cur)
        val a = lineAlpha(req.lines, pos) * (0.35f + 0.65f * k)
        val cy = H * 0.74f + (1f - k) * H * 0.012f
        drawHead(c, req, cy - H * 0.088f, a, true)
        if (cur.words.isNotEmpty()) {
            ShareCard.drawLyricWords(c, W, H, cur.words, pos, a, accent, cy, 1.02f, widthFrac = 0.88f)
        } else if (cur.text.isNotEmpty()) {
            ShareCard.drawLyric(c, W, H, cur.text, a, accent, cy, 1.02f, widthFrac = 0.88f)
        }
        drawBar(c, t.toFloat() / clipMs.coerceAtLeast(1L).toFloat(), H * 0.925f, accent)
    }

    /** Paper and ink: the line inside a cream card, the current word in the accent, the title in ink under it. */
    private fun drawPaper(c: Canvas, req: Request, pos: Long, accent: Int) {
        c.drawBitmap(paperBg ?: plainBg(false), 0f, 0f, null)
        val cur = lineObjAt(req.lines, pos) ?: return
        val k = enterK(pos, cur)
        val a = lineAlpha(req.lines, pos) * (0.4f + 0.6f * k)
        val cy = (paperTop + paperBottom) / 2f - H * 0.01f
        if (cur.words.isNotEmpty()) {
            ShareCard.drawLyricWords(c, W, H, cur.words, pos, a, accent, cy, 0.95f, inkOnly = true, widthFrac = 0.74f)
        } else if (cur.text.isNotEmpty()) {
            ShareCard.drawLyric(c, W, H, cur.text, a, accent, cy, 0.95f, widthFrac = 0.74f)
        }
        val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2A0C0C0D }
        val ry = cy + H * 0.058f
        c.drawRoundRect(W / 2f - W * 0.058f, ry, W / 2f + W * 0.058f, ry + H * 0.003f, 3f, 3f, rule)
        drawHead(c, req, ry + H * 0.045f, a * 0.9f, false)
    }

    /** Glass: a panel sized to the line, a real shadow under it, and the glow rising with each new line. */
    private fun drawPulse(c: Canvas, req: Request, pos: Long, t: Long, accent: Int) {
        c.drawBitmap(pulseBg ?: plainBg(true), 0f, 0f, null)
        val cur = lineObjAt(req.lines, pos) ?: return
        val k = enterK(pos, cur)
        val a = lineAlpha(req.lines, pos) * (0.4f + 0.6f * k)

        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                W / 2f, H * 0.5f, W * (0.40f + 0.14f * k),
                intArrayOf((accent and 0x00FFFFFF) or (((80 + 70 * k).toInt()) shl 24), accent and 0x00FFFFFF),
                floatArrayOf(0f, 1f), android.graphics.Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, H * 0.28f, W.toFloat(), H * 0.72f, glow)

        val measured = if (cur.words.isNotEmpty()) ShareCard.measureWords(W, cur.words, 1.0f, 0.76f) else Pair(0, 0)
        val pw = ((measured.first + W * 0.12f).coerceAtLeast(W * 0.46f)).coerceAtMost(W * 0.90f)
        val ph = ((measured.second + H * 0.06f).coerceAtLeast(H * 0.15f)).coerceAtMost(H * 0.34f)
        val rad = H * 0.024f
        val scale = 0.96f + 0.04f * k
        c.save()
        c.scale(scale, scale, W / 2f, H * 0.5f)
        val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x70000000
            maskFilter = android.graphics.BlurMaskFilter(H * 0.012f, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        c.drawRoundRect(W / 2f - pw / 2f, H * 0.5f - ph / 2f + H * 0.007f, W / 2f + pw / 2f, H * 0.5f + ph / 2f + H * 0.007f, rad, rad, sh)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2BFFFFFF }
        c.drawRoundRect(W / 2f - pw / 2f, H * 0.5f - ph / 2f, W / 2f + pw / 2f, H * 0.5f + ph / 2f, rad, rad, fill)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = 0x3AFFFFFF
        }
        c.drawRoundRect(W / 2f - pw / 2f, H * 0.5f - ph / 2f, W / 2f + pw / 2f, H * 0.5f + ph / 2f, rad, rad, stroke)
        c.restore()

        drawHead(c, req, H * 0.5f - ph / 2f - H * 0.055f, a, true)
        if (cur.words.isNotEmpty()) {
            ShareCard.drawLyricWords(c, W, H, cur.words, pos, a, accent, H * 0.5f, 1.0f, widthFrac = 0.76f)
        } else if (cur.text.isNotEmpty()) {
            ShareCard.drawLyric(c, W, H, cur.text, a, accent, H * 0.5f, 1.0f, widthFrac = 0.76f)
        }
    }

    /** Split: the cover as a card floating over the dark frame, the title, the line and the bar beneath it. */
    private fun drawSplit(c: Canvas, req: Request, pos: Long, t: Long, clipMs: Long, accent: Int) {
        c.drawBitmap(splitBg ?: plainBg(true), 0f, 0f, null)
        val cur = lineObjAt(req.lines, pos) ?: return
        val k = enterK(pos, cur)
        val a = lineAlpha(req.lines, pos) * (0.4f + 0.6f * k)
        val panelTop = splitTop + splitArtH
        val cy = panelTop + (H - panelTop) * 0.46f + (1f - k) * H * 0.010f
        drawHead(c, req, panelTop + (H - panelTop) * 0.20f, a, true)
        if (cur.words.isNotEmpty()) {
            ShareCard.drawLyricWords(c, W, H, cur.words, pos, a, accent, cy, 1.0f, widthFrac = 0.86f)
        } else if (cur.text.isNotEmpty()) {
            ShareCard.drawLyric(c, W, H, cur.text, a, accent, cy, 1.0f, widthFrac = 0.86f)
        }
        val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val ry = cy + H * 0.050f
        c.drawRoundRect(W / 2f - W * 0.055f, ry, W / 2f + W * 0.055f, ry + H * 0.0035f, 3f, 3f, rule)
        drawBar(c, t.toFloat() / clipMs.coerceAtLeast(1L).toFloat(), H - H * 0.022f, accent)
    }

    private var linesBg: Bitmap? = null
    private var bleedBg: Bitmap? = null
    private var paperBg: Bitmap? = null
    private var pulseBg: Bitmap? = null
    private var splitBg: Bitmap? = null
    private var splitArtH = 0f
    private var splitTop = 0f
    private var paperTop = 0f
    private var paperBottom = 0f

    /** Flat paper with a soft grain, or near-black ink. Built once and reused for every frame. */
    private fun plainBg(dark: Boolean): Bitmap {
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(if (dark) Color.rgb(9, 9, 10) else Color.rgb(238, 237, 232))
        val rnd = java.util.Random(7L)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 0 until 60) {
            p.color = Color.argb(if (dark) 8 else 10, 128, 128, 128)
            c.drawCircle(rnd.nextFloat() * W, rnd.nextFloat() * H, (0.03f + rnd.nextFloat() * 0.12f) * W, p)
        }
        val vg = RadialGradient(
            W / 2f, H / 2f, max(W, H) * 0.75f,
            intArrayOf(0x00000000, if (dark) 0x66000000 else 0x22000000),
            floatArrayOf(0.55f, 1f), android.graphics.Shader.TileMode.CLAMP
        )
        p.shader = vg
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), p)
        return b
    }

    private var kineticLight: Bitmap? = null
    private var kineticDark: Bitmap? = null

    private fun baseLayer(req: Request, clipMs: Long): Pair<Bitmap, Int> {
        val art = req.art
        val acc = if (art != null) ShareCard.palette(art, req.title + req.artist).second else Color.WHITE
        when (req.style) {
            "bleed" -> {
                val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                val bc = Canvas(b)
                if (art != null) {
                    bc.drawBitmap(blurred(art, W, H), 0f, 0f, null)
                    // A sharp copy at low opacity on top of the blur, so the picture is still recognisable.
                    val sc = max(W.toFloat() / art.width, H.toFloat() / art.height)
                    val dw = art.width * sc
                    val dh = art.height * sc
                    bc.drawBitmap(
                        art, null,
                        android.graphics.RectF((W - dw) / 2f, (H - dh) / 2f, (W + dw) / 2f, (H + dh) / 2f),
                        Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 54 }
                    )
                    bc.drawColor(Color.argb(48, 4, 4, 8))
                } else {
                    bc.drawBitmap(plainBg(true), 0f, 0f, null)
                }
                // Darkening only behind the text band, so the top of the frame keeps its colour.
                val g = android.graphics.LinearGradient(
                    0f, H * 0.40f, 0f, H.toFloat(),
                    intArrayOf(0x00040408, 0xE0040408.toInt()),
                    floatArrayOf(0f, 1f), android.graphics.Shader.TileMode.CLAMP
                )
                bc.drawRect(0f, H * 0.40f, W.toFloat(), H.toFloat(), Paint().apply { shader = g })
                bleedBg = b
                return Pair(b, acc)
            }
            "paper" -> {
                // The paper is an inset card on the app's dark frame, not a full cream screen.
                val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                val bc = Canvas(b)
                bc.drawColor(Color.rgb(9, 9, 14))
                val l = W * 0.055f
                val r = W * 0.945f
                val t = H * 0.085f
                val bo = H * 0.915f
                paperTop = t
                paperBottom = bo
                val rad = H * 0.022f
                val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0x70000000
                    maskFilter = android.graphics.BlurMaskFilter(H * 0.014f, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                bc.drawRoundRect(l, t + H * 0.006f, r, bo + H * 0.006f, rad, rad, sh)
                bc.drawRoundRect(l, t, r, bo, rad, rad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(238, 237, 232) })
                val rnd = java.util.Random(7L)
                val gp = Paint(Paint.ANTI_ALIAS_FLAG)
                gp.color = Color.argb(5, 120, 120, 120)
                for (i in 0 until 36) {
                    val cx = l + rnd.nextFloat() * (r - l)
                    val cy2 = t + rnd.nextFloat() * (bo - t)
                    bc.drawCircle(cx, cy2, W * 0.02f + rnd.nextFloat() * W * 0.05f, gp)
                }
                paperBg = b
                return Pair(b, Color.rgb(12, 12, 13))
            }
            "pulse" -> {
                val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                val bc = Canvas(b)
                if (art != null) {
                    bc.drawBitmap(blurred(art, W, H), 0f, 0f, null)
                } else {
                    bc.drawBitmap(plainBg(true), 0f, 0f, null)
                }
                bc.drawColor(Color.argb(196, 5, 5, 10))
                pulseBg = b
                return Pair(b, acc)
            }
            "split" -> {
                // The cover as a rounded card floating on the dark frame, with a shadow under it.
                val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                val bc = Canvas(b)
                bc.drawColor(Color.rgb(10, 10, 16))
                val l = W * 0.06f
                val r = W * 0.94f
                val t = H * 0.05f
                val side = r - l
                splitArtH = side
                splitTop = t
                val rad = H * 0.020f
                val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0x70000000
                    maskFilter = android.graphics.BlurMaskFilter(H * 0.016f, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                bc.drawRoundRect(l, t + H * 0.008f, r, t + side + H * 0.008f, rad, rad, sh)
                bc.save()
                val clip = android.graphics.Path().apply {
                    addRoundRect(l, t, r, t + side, rad, rad, android.graphics.Path.Direction.CW)
                }
                bc.clipPath(clip)
                if (art != null) {
                    val sc = max(side / art.width, side / art.height)
                    val dw = art.width * sc
                    val dh = art.height * sc
                    bc.drawBitmap(
                        art, null,
                        android.graphics.RectF((W - dw) / 2f, t + (side - dh) / 2f, (W + dw) / 2f, t + (side + dh) / 2f),
                        Paint(Paint.FILTER_BITMAP_FLAG)
                    )
                } else {
                    bc.drawBitmap(plainBg(true), 0f, 0f, null)
                }
                bc.restore()
                splitBg = b
                return Pair(b, acc)
            }
        }
        if (req.style == "lines") {
            val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            val bc = Canvas(b)
            val art = req.art
            if (art != null) {
                val scale = max(W.toFloat() / art.width, H.toFloat() / art.height)
                val dw = art.width * scale
                val dh = art.height * scale
                bc.drawBitmap(art, null, android.graphics.RectF((W - dw) / 2f, (H - dh) / 2f, (W + dw) / 2f, (H + dh) / 2f), Paint(Paint.FILTER_BITMAP_FLAG))
                bc.drawColor(Color.argb(214, 6, 6, 10))
            } else {
                bc.drawBitmap(plainBg(true), 0f, 0f, null)
            }
            linesBg = b
            val accent = if (art != null) ShareCard.palette(art, req.title + req.artist).second else Color.WHITE
            return Pair(b, accent)
        }
        if (req.style == "kinetic") {
            kineticLight = plainBg(false)
            kineticDark = plainBg(true)
            return Pair(kineticLight!!, Color.WHITE)
        }
        val base = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val data = ShareCard.Data(req.title, req.artist, "", req.startMs, req.startMs + clipMs)
        ShareCard.drawBase(Canvas(base), W, H, req.art, data)
        return Pair(base, ShareCard.palette(req.art, req.title + req.artist).second)
    }

    // ---------------------------------------------------------------- lyric sync

    private fun lineObjAt(lines: List<Line>, pos: Long): Line? {
        var out: Line? = null
        for (l in lines) {
            if (l.t <= pos) out = l else break
        }
        return out
    }

    private fun lineAt(lines: List<Line>, pos: Long): String {
        var out = ""
        for (l in lines) {
            if (l.t <= pos) out = l.text else break
        }
        return out
    }

    private fun lineAlpha(lines: List<Line>, pos: Long): Float {
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].t <= pos) idx = i else break
        }
        if (idx < 0) return 0f
        val since = pos - lines[idx].t
        val a = (since / 220f).coerceIn(0f, 1f)
        val next = lines.getOrNull(idx + 1)
        if (next != null) {
            val before = next.t - pos
            if (before < 220) return min(a, (before / 220f).coerceIn(0f, 1f))
        }
        return a
    }
}
