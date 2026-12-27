package com.vibe.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * The share card: one 1080x1350 image with the cover (or a colour field when a track has no cover), the title,
 * the artist, the lyric line the user picked and the VIBE mark. The same painter is used for the first frame of
 * the video card, so the image and the clip look like the same thing.
 */
object ShareCard {
    const val CARD_W = 1080

    /** 9:16 for stories and reels, 1:1 for a plain post. */
    const val STORY_H = 1920
    const val SQUARE_H = 1080
    const val CARD_H = STORY_H

    data class Data(
        val title: String,
        val artist: String,
        val lyric: String,
        val posMs: Long,
        val durMs: Long,
        val stamp: String = "",
        val square: Boolean = false
    ) {
        val h: Int get() = if (square) SQUARE_H else STORY_H
    }

    private val sans = Typeface.create("sans-serif", Typeface.NORMAL)
    private val sansBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val sansMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun isRtl(s: String): Boolean {
        for (ch in s) {
            val d = Character.getDirectionality(ch)
            if (d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) return true
            if (d == Character.DIRECTIONALITY_LEFT_TO_RIGHT) return false
        }
        return false
    }

    fun decodeArt(bytes: ByteArray?, maxSide: Int = 1024): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var scale = 1
            while (opts.outWidth / scale > maxSide || opts.outHeight / scale > maxSide) scale *= 2
            val o2 = BitmapFactory.Options().apply { inSampleSize = max(1, scale) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
        } catch (_: Throwable) {
            null
        }
    }

    /** Two colours for the background: a deep one and a brighter accent, taken from the cover. */
    fun palette(art: Bitmap?, seed: String): Pair<Int, Int> {
        if (art != null) {
            try {
                val small = Bitmap.createScaledBitmap(art, 12, 12, true)
                var r = 0L
                var g = 0L
                var b = 0L
                var n = 0
                var br = 0
                var bgc = 0
                var bb = 0
                var bLum = -1.0
                for (y in 0 until small.height) {
                    for (x in 0 until small.width) {
                        val p = small.getPixel(x, y)
                        val pr = Color.red(p)
                        val pg = Color.green(p)
                        val pb = Color.blue(p)
                        r += pr
                        g += pg
                        b += pb
                        n++
                        val lum = 0.299 * pr + 0.587 * pg + 0.114 * pb
                        if (lum > bLum) {
                            bLum = lum
                            br = pr
                            bgc = pg
                            bb = pb
                        }
                    }
                }
                if (n > 0) {
                    val avg = Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
                    val deep = mix(Color.BLACK, avg, 0.42f)
                    val accent = mix(avg, Color.WHITE, 0.25f)
                    return Pair(deep, if (bLum > 40) Color.rgb(br, bgc, bb) else accent)
                }
            } catch (_: Throwable) {
            }
        }
        // No cover: a stable colour per song, so the same track always gets the same card.
        val h = seed.hashCode()
        val hue = ((h % 360) + 360) % 360
        val c1 = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.55f, 0.32f))
        val c2 = Color.HSVToColor(floatArrayOf(((hue + 42) % 360).toFloat(), 0.62f, 0.62f))
        return Pair(c1, c2)
    }

    private fun mix(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(),
        (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(),
        (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt()
    )

    /** The static layer: background, cover, VIBE mark and the title block. Reused for every video frame. */
    fun drawBase(c: Canvas, w: Int, h: Int, art: Bitmap?, d: Data, alpha: Float = 1f) {
        val (deep, accent) = palette(art, d.title + d.artist)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        bg.shader = LinearGradient(0f, 0f, w * 0.4f, h.toFloat(), deep, mix(deep, accent, 0.55f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        if (art != null) {
            val cover = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            cover.alpha = (255 * alpha).toInt()
            val scale = max(w.toFloat() / art.width, h.toFloat() / art.height)
            val dw = art.width * scale
            val dh = art.height * scale
            val left = (w - dw) / 2f
            val top = (h - dh) / 2f
            c.drawBitmap(art, Rect(0, 0, art.width, art.height), RectF(left, top, left + dw, top + dh), cover)
            // A dark scrim so white type always reads, whatever the cover looks like.
            val scrim = Paint()
            scrim.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0x66000000, 0x99000000.toInt(), 0xCC000000.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), scrim)
        }

        // Accent glow, top right.
        val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        glow.shader = RadialGradient(
            w * 0.86f, h * 0.1f, w * 0.62f,
            intArrayOf((accent and 0x00FFFFFF) or 0x55000000, 0x00000000),
            null, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), glow)

        // VIBE mark, top left: wordmark plus a three-bar glyph.
        val markA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF2FFFFFF.toInt()
            textSize = w * 0.030f
            typeface = sansBold
            letterSpacing = 0.28f
        }
        c.drawText("VIBE", w * 0.075f, safeTop(h) + w * 0.018f, markA)
        val barW = w * 0.0075f
        val barBase = safeTop(h) + w * 0.018f
        val barHeights = floatArrayOf(0.020f, 0.034f, 0.026f)
        var bx = w * 0.075f + markA.measureText("VIBE") + w * 0.022f
        val bars = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent or 0xFF000000.toInt() }
        for (bh in barHeights) {
            c.drawRoundRect(bx, barBase - h * bh, bx + barW, barBase, barW / 2f, barW / 2f, bars)
            bx += barW * 2.1f
        }

        val rtl = isRtl(d.title) || isRtl(d.artist)

        // Title and artist, bottom.
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = w * 0.052f
            typeface = sansBold
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            textSize = w * 0.038f
            typeface = sans
        }
        val pad = w * 0.075f
        val maxText = (w - pad * 2).toInt()
        val titleLayout = layout(d.title.ifBlank { "VIBE" }, titlePaint, maxText, 2, rtl)
        val artistLayout = layout(d.artist.ifBlank { " " }, artistPaint, maxText, 1, rtl)
        val artistH = artistLayout.height.toFloat()
        val titleH = titleLayout.height.toFloat()
        val bottom = titleBaseline(h)
        c.save()
        c.translate(if (rtl) (w - pad) else pad, bottom - artistH - titleH - h * 0.012f)
        titleLayout.draw(c)
        c.translate(0f, titleH + h * 0.012f)
        artistLayout.draw(c)
        c.restore()
    }

    /* Story platforms draw their own controls over the bottom and the top of a 9:16 frame. Everything the card
       says stays inside this box: 12% down, 22% up from the bottom. A square card keeps a smaller margin. */
    fun safeTop(h: Int): Float = h * (if (h > 1400) 0.125f else 0.085f)
    fun safeBottom(h: Int): Float = h * (if (h > 1400) 0.215f else 0.105f)
    fun lyricCenter(h: Int): Float = safeTop(h) + (h - safeTop(h) - safeBottom(h)) * 0.42f
    fun titleBaseline(h: Int): Float = h - safeBottom(h)

    private fun layout(text: String, p: TextPaint, width: Int, maxLines: Int, rtl: Boolean): StaticLayout {
        val b = StaticLayout.Builder.obtain(text, 0, text.length, p, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.08f)
            .setMaxLines(maxLines)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
        if (rtl) b.setTextDirection(TextDirectionHeuristics.RTL) else b.setTextDirection(TextDirectionHeuristics.LTR)
        return b.build()
    }

    /** The lyric line: centred, sized to fit, Arabic stays right-to-left and correctly shaped. */
    // Shaping Arabic text is expensive, and the video draws the same line for dozens of frames in a row.
    // One entry of cache turns a per-frame layout into a per-line one.
    private var lyrKey = ""
    private var lyrLayout: StaticLayout? = null
    private val lyrPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = sansMedium }

    /** One word of a timed line, with the colour or effect tag the .lrc carried for it. */
    class Word(val t: Long, val x: String, val tag: String = "")

    /** The colour vocabulary the lyric panel uses, mirrored here so a video frame matches the app. */
    private val WCOL = mapOf(
        "r" to 0xFFFF5F5F.toInt(), "g" to 0xFF4ADE80.toInt(), "b" to 0xFF5AA8FF.toInt(),
        "y" to 0xFFFFD93D.toInt(), "o" to 0xFFFF9A3D.toInt(), "p" to 0xFFB98CFF.toInt(),
        "c" to 0xFF5EE7E7.toInt(), "w" to 0xFFFFFFFF.toInt()
    )
    private val WFX = mapOf(
        "gold" to 0xFFFFD76A.toInt(), "silver" to 0xFFEAF0F7.toInt(),
        "hearts" to 0xFFFF6B8A.toInt(), "blood" to 0xFFC1121F.toInt()
    )

    /** Ink and its faded tone, for the paper style, where tag colours are deliberately ignored. */
    private val INK = 0xFF0C0C0D.toInt()
    private val INK_DIM = 0xFF807E78.toInt()

    private var wordKey = ""
    private var wordLayout: StaticLayout? = null

    /**
     * Draw a timed line word by word, in the colours the .lrc asked for, with the words already sung at full
     * strength and the rest dimmed. Colours come from the same two tables the lyric panel uses, so a frame of the
     * video and the app show the same thing. Built as spans so Arabic still shapes and reads right to left.
     */
    fun drawLyricWords(
        c: Canvas,
        w: Int,
        h: Int,
        words: List<Word>,
        pos: Long,
        alpha: Float = 1f,
        accent: Int = Color.WHITE,
        cy: Float = -1f,
        scale: Float = 1f,
        inkOnly: Boolean = false,
        widthFrac: Float = 0.94f
    ) {
        if (words.isEmpty()) return
        var sung = -1
        for (i in words.indices) {
            if (words[i].t <= pos) sung = i else break
        }
        val text = words.joinToString(" ") { it.x }
        if (text.isBlank()) return
        val rtl = isRtl(text)
        var size = w * 0.072f
        if (text.length > 40) size = w * 0.060f
        if (text.length > 90) size = w * 0.050f
        if (text.length > 160) size = w * 0.042f
        size *= scale
        val p = lyrPaint.apply {
            color = Color.WHITE
            this.textSize = size
            this.alpha = (255 * alpha).toInt()
            setShadowLayer(w * 0.012f, 0f, w * 0.004f, 0x99000000.toInt())
        }
        val maxWidth = (w * widthFrac).toInt()
        val key = size.toInt().toString() + "|" + maxWidth + "|" + rtl + "|" + sung + "|" + text
        val lay = if (key == wordKey && wordLayout != null) {
            wordLayout!!
        } else {
            val sp = android.text.SpannableString(text)
            var idx = 0
            for (i in words.indices) {
                val wx = words[i].x
                val a = idx
                val b = (idx + wx.length).coerceAtMost(text.length)
                if (b > a) {
                    val tag = words[i].tag
                    val base = if (inkOnly) null else (WCOL[tag] ?: WFX[tag])
                    val col = when {
                        base != null -> base
                        inkOnly && i == sung -> accent
                        inkOnly && i < sung -> INK
                        inkOnly -> INK_DIM
                        i <= sung -> accent
                        else -> Color.WHITE
                    }
                    val strength = if (i <= sung) 1f else 0.45f
                    val argb = (col and 0x00FFFFFF) or ((((strength * 255f) * alpha).toInt().coerceIn(0, 255)) shl 24)
                    sp.setSpan(
                        android.text.style.ForegroundColorSpan(argb), a, b,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    if (i == sung) {
                        sp.setSpan(
                            android.text.style.RelativeSizeSpan(1.10f), a, b,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                idx = b + 1
            }
            val bb = StaticLayout.Builder.obtain(sp, 0, sp.length, p, maxWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.16f)
                .setMaxLines(4)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
            if (rtl) bb.setTextDirection(TextDirectionHeuristics.RTL)
            else bb.setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            val built = bb.build()
            wordKey = key
            wordLayout = built
            built
        }
        val center = if (cy < 0f) lyricCenter(h) else cy
        c.save()
        c.translate((w - maxWidth) / 2f, center - lay.height / 2f)
        lay.draw(c)
        c.restore()

        if (cy < 0f) {
            val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accent
                this.alpha = (140 * alpha).toInt()
            }
            val ry = center + lay.height / 2f + h * 0.022f
            c.drawRoundRect(w / 2f - w * 0.035f, ry, w / 2f + w * 0.035f, ry + h * 0.0035f, 3f, 3f, rule)
        }
    }

    fun drawLyric(
        c: Canvas,
        w: Int,
        h: Int,
        text: String,
        alpha: Float = 1f,
        accent: Int = Color.WHITE,
        cy: Float = -1f,
        scale: Float = 1f,
        widthFrac: Float = 0.94f
    ) {
        if (text.isBlank()) return
        val rtl = isRtl(text)
        var size = w * 0.072f
        if (text.length > 40) size = w * 0.060f
        if (text.length > 90) size = w * 0.050f
        if (text.length > 160) size = w * 0.042f
        val p = lyrPaint.apply {
            color = Color.WHITE
            this.textSize = size
            this.alpha = (255 * alpha).toInt()
            setShadowLayer(w * 0.012f, 0f, w * 0.004f, 0x99000000.toInt())
        }
        val maxWidth = (w * widthFrac).toInt()
        val key = size.toInt().toString() + "|" + maxWidth + "|" + rtl + "|" + text
        val lay = if (key == lyrKey && lyrLayout != null) {
            lyrLayout!!
        } else {
            val b = StaticLayout.Builder.obtain(text, 0, text.length, p, maxWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.16f)
                .setMaxLines(4)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
            if (rtl) b.setTextDirection(TextDirectionHeuristics.RTL)
            else b.setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            val built = b.build()
            lyrKey = key
            lyrLayout = built
            built
        }
        val center = if (cy < 0f) lyricCenter(h) else cy
        c.save()
        c.translate((w - maxWidth) / 2f, center - lay.height / 2f)
        lay.draw(c)
        c.restore()

        if (cy < 0f) {
            // A short accent rule under the line, the same mark the app uses above a lyric.
            val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accent
                this.alpha = (140 * alpha).toInt()
            }
            val ry = center + lay.height / 2f + h * 0.022f
            c.drawRoundRect(w / 2f - w * 0.035f, ry, w / 2f + w * 0.035f, ry + h * 0.0035f, 3f, 3f, rule)
        }
    }

    /** The width and height a line of words will occupy at a given scale, so a panel can hug it. */
    fun measureWords(w: Int, words: List<Word>, scale: Float, widthFrac: Float = 0.94f): Pair<Int, Int> {
        if (words.isEmpty()) return Pair(0, 0)
        val text = words.joinToString(" ") { it.x }
        var size = w * 0.072f
        if (text.length > 40) size = w * 0.060f
        if (text.length > 90) size = w * 0.050f
        if (text.length > 160) size = w * 0.042f
        size *= scale
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
        }
        val maxWidth = (w * widthFrac).toInt()
        val b = StaticLayout.Builder.obtain(text, 0, text.length, p, maxWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.16f)
        if (isRtl(text)) b.setTextDirection(TextDirectionHeuristics.RTL)
        else b.setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
        val lay = b.build()
        return Pair(lay.width, lay.height)
    }

    /** Thin progress hairline at the very bottom of the card. */
    fun drawProgress(c: Canvas, w: Int, h: Int, posMs: Long, durMs: Long, accent: Int) {
        val track = Paint().apply { color = 0x33FFFFFF }
        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val y = h - safeBottom(h) * 0.55f
        c.drawRect(0f, y, w.toFloat(), y + h * 0.004f, track)
        val f = if (durMs > 0) (posMs.toFloat() / durMs).coerceIn(0f, 1f) else 0f
        c.drawRect(0f, y, w * f, y + h * 0.004f, bar)
    }

    fun bitmap(art: Bitmap?, d: Data): Bitmap {
        val h = d.h
        val bmp = Bitmap.createBitmap(CARD_W, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val (_, accent) = palette(art, d.title + d.artist)
        drawBase(c, CARD_W, h, art, d)
        drawLyric(c, CARD_W, h, d.lyric, 1f, accent)
        drawProgress(c, CARD_W, h, d.posMs, d.durMs, accent)
        return bmp
    }

    /**
     * One recap card, story sized, drawn with the same painter as the share card: the cover blurred behind,
     * a kicker, one huge value, a label and a footer.
     */
    fun wrapped(art: Bitmap?, kicker: String, big: String, label: String, foot: String, seed: String): Bitmap {
        val h = STORY_H
        val bmp = Bitmap.createBitmap(CARD_W, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val (deep, accent) = palette(art, seed)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        bg.shader = LinearGradient(0f, 0f, CARD_W * 0.5f, h.toFloat(), deep, mix(deep, accent, 0.5f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, CARD_W.toFloat(), h.toFloat(), bg)
        if (art != null) {
            val cover = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            cover.alpha = 90
            val scale = max(CARD_W.toFloat() / art.width, h.toFloat() / art.height)
            val dw = art.width * scale
            val dh = art.height * scale
            c.drawBitmap(art, Rect(0, 0, art.width, art.height), RectF((CARD_W - dw) / 2f, (h - dh) / 2f, (CARD_W + dw) / 2f, (h + dh) / 2f), cover)
            val scrim = Paint()
            scrim.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0x99000000.toInt(), 0xCC000000.toInt()),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            c.drawRect(0f, 0f, CARD_W.toFloat(), h.toFloat(), scrim)
        }
        val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        glow.shader = RadialGradient(
            CARD_W * 0.85f, h * 0.12f, CARD_W * 0.7f,
            intArrayOf((accent and 0x00FFFFFF) or 0x55000000, 0x00000000), null, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, CARD_W.toFloat(), h.toFloat(), glow)

        val top = safeTop(h)
        val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF2FFFFFF.toInt()
            textSize = CARD_W * 0.030f
            typeface = sansBold
            letterSpacing = 0.28f
        }
        c.drawText("VIBE", CARD_W * 0.075f, top + CARD_W * 0.018f, mark)

        val kickerP = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent or 0xFF000000.toInt()
            textSize = CARD_W * 0.036f
            typeface = sansBold
            letterSpacing = 0.12f
        }
        val rtl = isRtl(kicker) || isRtl(big) || isRtl(label)
        val pad = CARD_W * 0.085f
        val maxW = (CARD_W - pad * 2).toInt()
        c.save()
        c.translate(if (rtl) CARD_W - pad else pad, h * 0.30f)
        val kl = layout(kicker.uppercase(Locale.US), kickerP, maxW, 2, rtl)
        kl.draw(c)
        c.restore()

        // The number is the point of the card: fit it to the width.
        var size = CARD_W * 0.26f
        val bigP = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = sansBold
        }
        val oneLine = big.replace("\n", " ")
        bigP.textSize = size
        while (bigP.measureText(oneLine) > maxW && size > CARD_W * 0.075f) {
            size -= CARD_W * 0.008f
            bigP.textSize = size
        }
        c.save()
        c.translate(if (rtl) CARD_W - pad else pad, h * 0.50f)
        val bl = layout(oneLine, bigP, maxW, 3, rtl)
        bl.draw(c)
        c.restore()

        val labelP = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            textSize = CARD_W * 0.042f
            typeface = sans
        }
        c.save()
        c.translate(if (rtl) CARD_W - pad else pad, h * 0.50f + bl.height + h * 0.02f)
        val ll = layout(label, labelP, maxW, 3, rtl)
        ll.draw(c)
        c.restore()

        val footP = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99FFFFFF.toInt()
            textSize = CARD_W * 0.030f
            typeface = sansMedium
            letterSpacing = 0.06f
        }
        c.save()
        c.translate(if (rtl) CARD_W - pad else pad, titleBaseline(h) - footP.textSize)
        layout(foot, footP, maxW, 2, rtl).draw(c)
        c.restore()
        return bmp
    }

    fun saveJpeg(bmp: Bitmap, dir: File, name: String): File {
        if (!dir.exists()) dir.mkdirs()
        val f = File(dir, name)
        FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 94, out) }
        return f
    }

    fun safeName(s: String): String {
        val t = s.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), " ").trim().replace(Regex("\\s+"), " ")
        return t.ifBlank { "VIBE" }.take(48)
    }

    fun uriFor(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)

    fun stamp(ms: Long): String {
        val total = ms / 1000L
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}
