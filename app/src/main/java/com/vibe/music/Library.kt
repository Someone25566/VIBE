package com.vibe.music

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class Song(
    val id: String,
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val duration: Long,
    val added: Long,
    val size: Long,
    val mime: String,
    val path: String,
    val name: String,
    val kind: String,
    val year: Int,
    val external: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("uri", uri.toString())
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("albumId", albumId)
        put("duration", duration)
        put("added", added)
        put("size", size)
        put("mime", mime)
        put("path", path)
        put("name", name)
        put("kind", kind)
        put("year", year)
        put("external", external)
    }

    companion object {
        fun fromJson(o: JSONObject): Song = Song(
            id = o.getString("id"),
            uri = Uri.parse(o.getString("uri")),
            title = o.optString("title"),
            artist = o.optString("artist"),
            album = o.optString("album"),
            albumId = o.optLong("albumId"),
            duration = o.optLong("duration"),
            added = o.optLong("added"),
            size = o.optLong("size"),
            mime = o.optString("mime"),
            path = o.optString("path"),
            name = o.optString("name"),
            kind = o.optString("kind", "other"),
            year = o.optInt("year"),
            external = o.optBoolean("external", true)
        )
    }
}

object Library {
    val songs = ConcurrentHashMap<String, Song>()
    private val transient = ConcurrentHashMap<String, Song>()
    private val edits = ConcurrentHashMap<String, Pair<String, String>>()

    private const val PREFS = "vibe"
    private const val EXTERNAL = "external"
    private const val UNKNOWN = "<unknown>"

    fun setEdits(json: String) {
        try {
            val o = JSONObject(json)
            edits.clear()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val e = o.optJSONObject(k) ?: continue
                edits[k] = Pair(e.optString("title"), e.optString("artist"))
            }
        } catch (_: Exception) {
        }
    }

    fun mediaItem(song: Song): MediaItem {
        val e = edits[song.id]
        val title = e?.first?.takeIf { it.isNotBlank() } ?: song.title
        val artist = e?.second?.takeIf { it.isNotBlank() } ?: song.artist
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(song.album)
        if (!song.external) meta.setArtworkUri(song.uri)
        return MediaItem.Builder()
            .setMediaId(song.id)
            .setUri(song.uri)
            .setMediaMetadata(meta.build())
            .build()
    }

    fun scan(context: Context): JSONArray {
        ArtLoader.clearMissing()
        val found = ArrayList<Song>()
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.IS_MUSIC,
            MediaStore.Audio.Media.IS_RINGTONE,
            MediaStore.Audio.Media.IS_NOTIFICATION,
            MediaStore.Audio.Media.IS_ALARM,
            MediaStore.Audio.Media.IS_PODCAST,
            MediaStore.Audio.Media.IS_AUDIOBOOK
        )
        try {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iAlbumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val iDuration = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val iMime = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val iYear = c.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
                val iMusic = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_MUSIC)
                val iRing = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_RINGTONE)
                val iNotif = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_NOTIFICATION)
                val iAlarm = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_ALARM)
                val iPod = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_PODCAST)
                val iBook = c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_AUDIOBOOK)
                while (c.moveToNext()) {
                    val size = c.getLong(iSize)
                    if (size <= 0L) continue
                    val id = c.getLong(iId)
                    val name = c.getString(iName) ?: ""
                    val path = c.getString(iPath) ?: ""
                    val mime = c.getString(iMime) ?: ""
                    val isTone = c.getInt(iRing) != 0 || c.getInt(iNotif) != 0 || c.getInt(iAlarm) != 0
                    val isPodcast = c.getInt(iPod) != 0 || c.getInt(iBook) != 0
                    val title = c.getString(iTitle)?.takeIf { it.isNotBlank() }
                        ?: name.substringBeforeLast('.', name)
                    found.add(
                        Song(
                            id = id.toString(),
                            uri = android.content.ContentUris.withAppendedId(collection, id),
                            title = title,
                            artist = tag(c.getString(iArtist)),
                            album = tag(c.getString(iAlbum)),
                            albumId = c.getLong(iAlbumId),
                            duration = c.getLong(iDuration),
                            added = c.getLong(iAdded),
                            size = size,
                            mime = mime,
                            path = path,
                            name = name,
                            kind = classify(path, name, mime, c.getInt(iMusic) != 0, isTone, isPodcast),
                            year = c.getInt(iYear),
                            external = false
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }

        for (s in loadExternal(context)) found.add(s)
        for (s in transient.values) found.add(s)

        songs.clear()
        val out = JSONArray()
        for (s in found) {
            songs[s.id] = s
            out.put(s.toJson())
        }
        return out
    }

    fun registerTransient(song: Song) {
        transient[song.id] = song
        songs[song.id] = song
    }

    fun addExternal(context: Context, uris: List<Uri>): Int {
        val list = loadStored(context)
        var added = 0
        for (uri in uris) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val song = fromUri(context, uri) ?: continue
            if (list.any { it.id == song.id }) continue
            list.add(song)
            songs[song.id] = song
            added++
        }
        saveStored(context, list)
        return added
    }

    fun removeExternal(context: Context, id: String) {
        val list = loadStored(context)
        list.removeAll { it.id == id }
        saveStored(context, list)
        transient.remove(id)
        songs.remove(id)
    }

    fun fromUri(context: Context, uri: Uri): Song? {
        var name = ""
        var size = 0L
        var mime = context.contentResolver.getType(uri) ?: ""
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (n >= 0) name = c.getString(n) ?: ""
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        } catch (_: Exception) {
        }
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var duration = 0L
        var ok = false
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (mime.isBlank()) mime = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: ""
            ok = true
        } catch (_: Exception) {
        } finally {
            try {
                r.release()
            } catch (_: Exception) {
            }
        }
        val audioLike = mime.startsWith("audio/") || mime == "application/ogg" || mime == "application/x-ogg"
        if (!ok && !audioLike) return null
        val fileName = name.ifBlank { uri.lastPathSegment ?: "audio" }
        return Song(
            id = "x" + Integer.toHexString(uri.toString().hashCode()),
            uri = uri,
            title = title?.takeIf { it.isNotBlank() } ?: fileName.substringBeforeLast('.', fileName),
            artist = tag(artist),
            album = tag(album),
            albumId = 0L,
            duration = duration,
            added = System.currentTimeMillis() / 1000,
            size = size,
            mime = mime,
            path = "",
            name = fileName,
            kind = "other",
            year = 0,
            external = true
        )
    }

    private fun loadExternal(context: Context): List<Song> {
        val out = ArrayList<Song>()
        for (s in loadStored(context)) {
            val readable = try {
                context.contentResolver.openAssetFileDescriptor(s.uri, "r")?.use { true } ?: false
            } catch (_: Exception) {
                false
            }
            if (readable) out.add(s)
        }
        return out
    }

    private fun loadStored(context: Context): MutableList<Song> {
        val list = ArrayList<Song>()
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(EXTERNAL, null) ?: return list
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) list.add(Song.fromJson(arr.getJSONObject(i)))
        } catch (_: Exception) {
        }
        return list
    }

    private fun saveStored(context: Context, list: List<Song>) {
        val arr = JSONArray()
        for (s in list) arr.put(s.toJson())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(EXTERNAL, arr.toString()).apply()
    }

    private fun tag(value: String?): String {
        if (value == null) return ""
        val v = value.trim()
        return if (v.isEmpty() || v == UNKNOWN) "" else v
    }

    private fun classify(
        path: String,
        name: String,
        mime: String,
        isMusic: Boolean,
        isTone: Boolean,
        isPodcast: Boolean
    ): String {
        val p = path.lowercase()
        val n = name.lowercase()
        if (isTone) return "tones"
        if (isPodcast) return "podcasts"
        if (p.contains("voice note") || p.contains("voice message") || p.contains("ptt") || n.startsWith("ptt-") ||
            (p.contains("whatsapp") && (n.endsWith(".opus") || mime == "audio/ogg" || mime == "audio/opus") && !n.startsWith("aud-")) ||
            (p.contains("telegram") && (n.endsWith(".ogg") || n.endsWith(".opus")))
        ) return "voice"
        if (p.contains("record") || n.startsWith("recording") || n.startsWith("voice ") || n.startsWith("rec_")) return "recordings"
        if (isMusic) return "music"
        return "other"
    }
}
