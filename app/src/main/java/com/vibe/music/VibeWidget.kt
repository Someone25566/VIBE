package com.vibe.music

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.widget.RemoteViews
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Home-screen "now playing" widget: rounded cover on the left, title and artist, the current lyric line, a thin
 * progress bar in the song's own accent colour, and prev / play-pause / next.
 *
 * The playback service saves what is playing with [save] and moves the bar with [tick]. The page owns the timed
 * lyric lines and hands them over with [saveLines]; this file only picks the line that matches the player position,
 * so the widget can never disagree with what the app is showing.
 */
class VibeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        update(context)
    }

    override fun onEnabled(context: Context) {
        update(context)
    }

    companion object {
        const val ACT_TOGGLE = "com.vibe.music.widget.TOGGLE"
        const val ACT_NEXT = "com.vibe.music.widget.NEXT"
        const val ACT_PREV = "com.vibe.music.widget.PREV"

        private const val PREFS = "vibe_widget"

        /** The app's own accent, used when a song has no cover to take a colour from. */
        private val FALLBACK_ACCENT = Pair(Color.rgb(124, 108, 255), Color.rgb(47, 211, 182))
        private val exec = Executors.newSingleThreadExecutor()

        /** Position and length of the current song, kept off the prefs so a one-second tick writes nothing to disk. */
        @Volatile
        private var posMs = 0L

        @Volatile
        private var durMs = 0L

        /** Decoded cover and its accent colour per song id, so a tick never decodes artwork again. */
        private val artCache = HashMap<String, Bitmap>()
        private val accentCache = HashMap<String, Pair<Int, Int>>()

        fun save(
            context: Context,
            id: String,
            title: String,
            artist: String,
            playing: Boolean,
            pos: Long = 0L,
            dur: Long = 0L
        ) {
            posMs = pos
            durMs = dur
            val e = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (id.isNotEmpty()) e.putString("id", id)
            e.putString("title", title)
                .putString("artist", artist)
                .putBoolean("playing", playing)
                .apply()
        }

        /**
         * The timed lyric lines of the song the page is playing, as {"id":..,"lines":[[timeMs,"text"],..]}.
         * Pushed by the page whenever the lyrics of the current song change, so there is one parser and one truth.
         */
        fun saveLines(context: Context, json: String) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("lines", json)
                .apply()
        }

        /** Moves the bar and the lyric line without touching the cover, the title or the buttons. */
        fun tick(context: Context, pos: Long, dur: Long) {
            posMs = pos
            durMs = dur
            val app = context.applicationContext
            exec.execute {
                try {
                    val mgr = AppWidgetManager.getInstance(app)
                    val ids = mgr.getAppWidgetIds(ComponentName(app, VibeWidget::class.java))
                    if (ids.isEmpty()) return@execute
                    val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val id = sp.getString("id", "") ?: ""
                    val guard = VibeShared.halal
                    for (w in ids) {
                        val rv = RemoteViews(app.packageName, R.layout.widget_player)
                        rv.setTextViewText(R.id.w_lyric, if (guard) "" else currentLine(app, id, pos))
                        rv.setImageViewBitmap(R.id.w_bar, bar(app, w, id, pos, dur))
                        mgr.partiallyUpdateAppWidget(w, rv)
                    }
                } catch (_: Throwable) {
                }
            }
        }

        fun update(context: Context) {
            val app = context.applicationContext
            exec.execute {
                try {
                    val mgr = AppWidgetManager.getInstance(app)
                    val ids = mgr.getAppWidgetIds(ComponentName(app, VibeWidget::class.java))
                    if (ids.isNotEmpty()) render(app, mgr, ids)
                    val small = mgr.getAppWidgetIds(ComponentName(app, VibeWidgetSmall::class.java))
                    if (small.isNotEmpty()) renderSmall(app, mgr, small)
                    val fav = mgr.getAppWidgetIds(ComponentName(app, VibeFavWidget::class.java))
                    if (fav.isNotEmpty()) renderFav(app, mgr, fav)
                } catch (_: Throwable) {
                }
            }
        }

        /** Favorite song ids (first few that exist in the library) pushed from the page. */
        fun saveFavorites(context: Context, json: String) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("favs", json).apply()
        }

        /** The lyric line that belongs at [pos], using the same rule the app's own lyric line uses. */
        private fun currentLine(ctx: Context, id: String, pos: Long): String {
            if (id.isEmpty()) return ""
            val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("lines", "") ?: return ""
            return try {
                val o = JSONObject(raw)
                val pushed = o.optString("id")
                if (id.isNotEmpty() && pushed != id) return ""
                if (id.isEmpty() && pushed.isEmpty()) return ""
                val arr = o.optJSONArray("lines") ?: return ""
                var out = ""
                val at = pos + 120L
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONArray(i) ?: continue
                    if (e.optLong(0) <= at) out = e.optString(1) else break
                }
                out
            } catch (_: Throwable) {
                ""
            }
        }

        private fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

        /** Bar width in dp for one widget instance: its own width minus padding, cover and the gap. */
        private fun barWidthDp(ctx: Context, widgetId: Int): Float {
            val mgr = AppWidgetManager.getInstance(ctx)
            val opts: Bundle = try {
                mgr.getAppWidgetOptions(widgetId)
            } catch (_: Throwable) {
                Bundle()
            }
            var w = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            if (w <= 0) w = 250
            // padding 12 + 12, cover 92, gap 14
            return (w - 24 - 92 - 14).toFloat().coerceAtLeast(40f)
        }

        /**
         * The progress bar as a bitmap, because a RemoteViews ProgressBar cannot take the song's accent. Ten dp
         * tall so the knob fits: a four dp rounded track, a violet-to-teal fill in the song's own colours, and a
         * round knob at the head, which is the shape the app's own seek bar uses.
         */
        private fun bar(ctx: Context, widgetId: Int, id: String, pos: Long, dur: Long): Bitmap {
            val h = dp(ctx, 10f).coerceAtLeast(6)
            val w = dp(ctx, barWidthDp(ctx, widgetId)).coerceAtLeast(dp(ctx, 40f))
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val trackH = dp(ctx, 4f).coerceAtLeast(3).toFloat()
            val ty = (h - trackH) / 2f
            val r = trackH / 2f
            p.color = Color.argb(46, 255, 255, 255)
            c.drawRoundRect(RectF(0f, ty, w.toFloat(), ty + trackH), r, r, p)

            val pair = accentOf(ctx, id)
            val d = if (dur > 0) dur else 1L
            val frac = (pos.toFloat() / d.toFloat()).coerceIn(0f, 1f)
            if (id.isNotEmpty() && frac > 0f) {
                val fw = (w * frac).coerceAtLeast(trackH)
                p.shader = android.graphics.LinearGradient(
                    0f, 0f, w.toFloat(), 0f,
                    intArrayOf(pair.first, pair.second), floatArrayOf(0f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                c.drawRoundRect(RectF(0f, ty, fw, ty + trackH), r, r, p)
                p.shader = null
                val knob = dp(ctx, 9f).coerceAtLeast(4).toFloat()
                p.color = pair.second
                val kx = fw.coerceIn(knob / 2f, w - knob / 2f)
                c.drawCircle(kx, h / 2f, knob / 2f, p)
            }
            return b
        }

        /** The song's own two accent colours, taken from its cover with the same palette code the app uses. */
        private fun accentOf(ctx: Context, id: String): Pair<Int, Int> {
            accentCache[id]?.let { return it }
            val pair = try {
                val src = source(ctx, id)
                if (src == null) FALLBACK_ACCENT else ShareCard.palette(src, "").let { Pair(it.first, it.second) }
            } catch (_: Throwable) {
                FALLBACK_ACCENT
            }
            accentCache[id] = pair
            if (accentCache.size > 8) accentCache.keys.firstOrNull()?.let { accentCache.remove(it) }
            return pair
        }

        private fun source(ctx: Context, id: String): Bitmap? {
            artCache[id]?.let { return it }
            return try {
                val bytes = ArtLoader.bytes(ctx, id) ?: return null
                val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                artCache[id] = src
                if (artCache.size > 8) artCache.keys.firstOrNull()?.let { artCache.remove(it) }
                src
            } catch (_: Throwable) {
                null
            }
        }

        private fun cover(ctx: Context, id: String, size: Int, radius: Float): Bitmap? {
            return try {
                val src = source(ctx, id) ?: savedCover(ctx)
                if (src == null) null else rounded(src, size, radius)
            } catch (_: Throwable) {
                null
            }
        }

        /** The cover the service wrote to disk when the song started, so the widget does not need the page alive. */
        private fun savedCover(ctx: Context): Bitmap? {
            return try {
                val f = File(ctx.cacheDir, "widget_cover.jpg")
                if (!f.exists() || f.length() < 256L) return null
                BitmapFactory.decodeFile(f.absolutePath)
            } catch (_: Throwable) {
                null
            }
        }

        /** Called by the service when the song changes: keep the cover on disk for the widget. */
        fun saveCover(context: Context, id: String) {
            if (id.isEmpty()) return
            val app = context.applicationContext
            exec.execute {
                try {
                    val bytes = ArtLoader.bytes(app, id) ?: return@execute
                    val f = File(app.cacheDir, "widget_cover.jpg")
                    f.outputStream().use { it.write(bytes) }
                } catch (_: Throwable) {
                }
            }
        }

        /** A drawn stand-in for a song with no cover: the app's own dark tile with the wordmark, never a bare box. */
        private fun tile(ctx: Context, size: Int, radius: Float): Bitmap {
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = Color.rgb(23, 23, 34)
            c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, p)
            p.color = Color.argb(150, 255, 255, 255)
            p.textSize = size * 0.26f
            p.typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
            p.textAlign = Paint.Align.CENTER
            c.drawText("VIBE", size / 2f, size / 2f - (p.descent() + p.ascent()) / 2f, p)
            return b
        }

        private fun open(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        private fun renderSmall(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = sp.getString("id", "") ?: ""
            val playing = sp.getBoolean("playing", false)
            val rv = RemoteViews(ctx.packageName, R.layout.widget_small)
            val art = if (!VibeShared.halal && id.isNotEmpty()) cover(ctx, id, 360, 44f) else null
            rv.setImageViewBitmap(R.id.w_art, art ?: tile(ctx, 360, 44f))
            rv.setImageViewResource(R.id.w_play, if (playing) R.drawable.ic_w_pause else R.drawable.ic_w_play)
            val open = open(ctx)
            rv.setOnClickPendingIntent(R.id.w_root, open)
            rv.setOnClickPendingIntent(R.id.w_art, open)
            rv.setOnClickPendingIntent(R.id.w_play, service(ctx, ACT_TOGGLE))
            mgr.updateAppWidget(ids, rv)
        }

        private fun renderFav(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val list = ArrayList<String>()
            try {
                val arr = org.json.JSONArray(sp.getString("favs", "[]"))
                for (i in 0 until minOf(4, arr.length())) list.add(arr.optString(i))
            } catch (_: Throwable) {
            }
            val cells = intArrayOf(R.id.f_0, R.id.f_1, R.id.f_2, R.id.f_3)
            val rv = RemoteViews(ctx.packageName, R.layout.widget_fav)
            val guard = VibeShared.halal
            for (i in cells.indices) {
                val id = list.getOrNull(i)
                val art = if (id != null && !guard) cover(ctx, id, 200, 28f) else null
                rv.setImageViewBitmap(cells[i], art ?: tile(ctx, 200, 28f))
                val pi = if (id != null) PendingIntent.getActivity(
                    ctx, 100 + i,
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra("playId", id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                ) else open(ctx)
                rv.setOnClickPendingIntent(cells[i], pi)
            }
            rv.setOnClickPendingIntent(R.id.w_root, open(ctx))
            mgr.updateAppWidget(ids, rv)
        }

        private fun render(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = sp.getString("id", "") ?: ""
            val title = sp.getString("title", "") ?: ""
            val artist = sp.getString("artist", "") ?: ""
            val playing = sp.getBoolean("playing", false)
            val guard = VibeShared.halal

            for (w in ids) {
                val rv = RemoteViews(ctx.packageName, R.layout.widget_player)
                rv.setTextViewText(R.id.w_title, if (guard || title.isBlank()) "VIBE" else title)
                rv.setTextViewText(R.id.w_artist, if (guard) "" else artist.ifBlank { ctx.getString(R.string.widget_idle) })
                rv.setTextViewText(R.id.w_lyric, if (guard) "" else currentLine(ctx, id, posMs))

                val artSize = dp(ctx, 92f)
                val art = if (!guard && id.isNotEmpty()) cover(ctx, id, artSize, dp(ctx, 10f).toFloat()) else null
                rv.setImageViewBitmap(R.id.w_art, art ?: tile(ctx, artSize, dp(ctx, 10f).toFloat()))

                rv.setImageViewBitmap(R.id.w_bar, bar(ctx, w, if (guard) "" else id, posMs, durMs))
                rv.setImageViewResource(R.id.w_play, if (playing) R.drawable.ic_w_pause else R.drawable.ic_w_play)

                val open = open(ctx)
                rv.setOnClickPendingIntent(R.id.w_root, open)
                rv.setOnClickPendingIntent(R.id.w_art, open)
                rv.setOnClickPendingIntent(R.id.w_play, service(ctx, ACT_TOGGLE))
                rv.setOnClickPendingIntent(R.id.w_next, service(ctx, ACT_NEXT))
                rv.setOnClickPendingIntent(R.id.w_prev, service(ctx, ACT_PREV))
                mgr.updateAppWidget(w, rv)
            }
        }

        private fun service(ctx: Context, action: String): PendingIntent =
            PendingIntent.getService(
                ctx, action.hashCode(),
                Intent(ctx, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        private fun rounded(src: Bitmap, size: Int, radius: Float): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, p)
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            val side = minOf(src.width, src.height)
            val from = Rect((src.width - side) / 2, (src.height - side) / 2, (src.width + side) / 2, (src.height + side) / 2)
            c.drawBitmap(src, from, Rect(0, 0, size, size), p)
            return out
        }
    }
}

/** 2x2 widget: just the cover with a play / pause button. */
class VibeWidgetSmall : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        VibeWidget.update(context)
    }

    override fun onEnabled(context: Context) {
        VibeWidget.update(context)
    }
}

/** 2x2 widget: four favorite covers, tap one to play it. */
class VibeFavWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        VibeWidget.update(context)
    }

    override fun onEnabled(context: Context) {
        VibeWidget.update(context)
    }
}
