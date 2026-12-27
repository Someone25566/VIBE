package com.vibe.music

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

object VibeShared {
    @Volatile
    var sleepEnd: Long = 0L

    @Volatile
    var sleepEot: Boolean = false

    /**
     * Per-song play ranges: start and end in milliseconds. The audio file is never cut, so lyric timings stay valid.
     * Pushed from the page and enforced by the service.
     */
    @Volatile
    var trims: Map<String, LongArray> = emptyMap()

    fun trimOf(id: String?): LongArray? {
        if (id == null) return null
        val a = trims[id] ?: return null
        return if (a.size == 2 && a[1] > a[0] + 1000L) a else null
    }

    /** Halal screen sharing: hide song title, artist and cover from the notification and lock screen. */
    @Volatile
    var halal: Boolean = false

    /** Set by the service: re-publishes the media metadata so the notification picks up a changed [halal]. */
    @Volatile
    var refresh: (() -> Unit)? = null

    @Volatile
    var autoAt: Long = 0L

    /** JSON describing the device equalizer (bands, range, frequencies); read by the UI bridge. */
    @Volatile
    var eqInfo: String = ""

    /** Errors the service recovers from by itself (output switch, network blip). The UI must not skip on these. */
    fun recoverable(code: Int): Boolean = code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
        code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
        code == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED ||
        code == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED ||
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var exo: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepLevel = 1f
    private var inLevel = 1f
    private var crossMs = 0L
    private var tail: ExoPlayer? = null
    private var tailReady = false
    private var tailFor: String? = null
    private var fading = false
    private var fadeAtPos = 0L
    private var seekAt = 0L
    private var latMeasured = false
    private var latencyMs = DEFAULT_LATENCY_MS
    private var phase = PH_NONE
    private var phaseStart = 0L
    private var incomingSwitched = false
    private var warm = false
    private var syncBias = 0L
    private var syncTries = 0
    private var lastSyncAt = 0L
    private var tailSkip: String? = null
    private var tailLevel = 1f
    private var pauseLevel = 1f
    private var pauseFadeOn = true
    private var rampFrom = 1f
    private var rampTo = 1f
    private var rampStart = 0L
    private var rampMs = 1L
    private var rampPausing = false
    private var autoOn = false
    private var autoMs = 8000L
    private var curCross = 0L
    private var autoMix: AutoMix? = null
    private var retries = 0
    private var retryAt = 0L
    private var waitingNet = false
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var dead = false
    private var eq: Equalizer? = null
    private var bassFx: BassBoost? = null
    private var virtFx: Virtualizer? = null
    private var fxSession = -1
    private var eqJson = ""

    private val rampStep = object : Runnable {
        override fun run() {
            val f = ((SystemClock.uptimeMillis() - rampStart).toFloat() / rampMs.toFloat()).coerceIn(0f, 1f)
            val e = f * f * (3f - 2f * f)
            pauseLevel = rampFrom + (rampTo - rampFrom) * e
            updateVolume()
            if (f >= 1f) {
                if (rampPausing) {
                    rampPausing = false
                    exo?.pause()
                    pauseLevel = 1f
                    updateVolume()
                }
                return
            }
            handler.postDelayed(this, 16L)
        }
    }

    private inner class FadePlayer(p: Player) : ForwardingPlayer(p) {
        override fun play() = fadeIn()
        override fun pause() = fadeOut()
        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) fadeIn() else fadeOut()
        }

        // Halal screen sharing: notification, lock screen and media controls show no song info.
        override fun getMediaMetadata(): MediaMetadata {
            val m = super.getMediaMetadata()
            if (!VibeShared.halal) return m
            return MediaMetadata.Builder().setTitle("VIBE").build()
        }
    }

    private val sleepStep = object : Runnable {
        override fun run() {
            val p = exo ?: return
            sleepLevel -= 1f / SLEEP_STEPS
            if (sleepLevel <= 0f) {
                p.pause()
                sleepLevel = 1f
                updateVolume()
                VibeShared.sleepEnd = 0L
                return
            }
            updateVolume()
            handler.postDelayed(this, SLEEP_FADE_MS / SLEEP_STEPS)
        }
    }

    private val sleepRunnable = Runnable {
        sleepLevel = 1f
        handler.post(sleepStep)
    }

    private val crossTick = object : Runnable {
        override fun run() {
            // A throw here would kill the whole service (and the app); recover to a plain state instead.
            try {
                tickCross()
            } catch (_: Exception) {
                fading = false
                phase = PH_NONE
                inLevel = 1f
                try { updateVolume() } catch (_: Exception) {}
                releaseTail()
            }
            if (!dead) handler.postDelayed(this, if (fading || warm) 30L else 150L)
        }
    }

    private val callback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_SLEEP, Bundle.EMPTY))
                .add(SessionCommand(ACTION_XFADE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_PFADE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_AUTOMIX, Bundle.EMPTY))
                .add(SessionCommand(ACTION_EQ, Bundle.EMPTY))
                .add(SessionCommand(ACTION_MULTI, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SHUF, Bundle.EMPTY))
                .add(SessionCommand(ACTION_REP, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setCustomLayout(customLayout(session.player))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_SLEEP -> {
                    setSleep(args.getInt("minutes", 0), args.getBoolean("eot", false))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_XFADE -> {
                    setCross(args.getInt("seconds", 0))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_AUTOMIX -> {
                    setAutoMix(args.getBoolean("on", false), args.getInt("seconds", 8))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_PFADE -> {
                    setPauseFade(args.getBoolean("on", true))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_EQ -> {
                    setEq(args.getString("json", "") ?: "")
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_MULTI -> {
                    val j = args.getString("json", "") ?: ""
                    getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putString("multi", j).apply()
                    applyMulti(j)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_SHUF -> {
                    val p = session.player
                    p.shuffleModeEnabled = !p.shuffleModeEnabled
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_REP -> {
                    val p = session.player
                    p.repeatMode = when (p.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
                if (uri != null) item.buildUpon().setUri(uri).build() else item
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }
    }

    /** Same as the default renderers, plus a pass-through tap that feeds the Now Playing visualizer. */
    private fun vizRenderers(): DefaultRenderersFactory = object : DefaultRenderersFactory(this) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf<AudioProcessor>(VibeViz.newProcessor(), VibeMulti.newProcessor()))
            .setAudioTrackBufferSizeProvider(bufferProvider())
            .build()
    }

    /**
     * Normal playback keeps ExoPlayer's default (large, device-scaled) AudioTrack buffer, which is what rides out
     * CPU hiccups. A small fixed buffer is only used while multi-output is on, so the copy can line up with it.
     */
    private fun bufferProvider(): androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackBufferSizeProvider {
        val normal = DefaultAudioTrackBufferSizeProvider.Builder().build()
        val fixed = DefaultAudioTrackBufferSizeProvider.Builder()
            .setMinPcmBufferDurationUs(VibeMulti.MAIN_BUFFER_US.toInt())
            .setMaxPcmBufferDurationUs(VibeMulti.MAIN_BUFFER_US.toInt())
            .build()
        return androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackBufferSizeProvider {
                minBufferSize, encoding, outputMode, pcmFrameSize, sampleRate, bitrate, maxSpeed ->
            (if (VibeMulti.on) fixed else normal)
                .getBufferSizeInBytes(minBufferSize, encoding, outputMode, pcmFrameSize, sampleRate, bitrate, maxSpeed)
        }
    }

    private fun buildPlayer(main: Boolean): ExoPlayer {
        val builder = (if (main) ExoPlayer.Builder(this, vizRenderers()) else ExoPlayer.Builder(this))
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                main
            )
        if (main) {
            builder.setHandleAudioBecomingNoisy(true)
            builder.setWakeMode(C.WAKE_MODE_LOCAL)
        }
        val player = builder.build()
        player.setSeekParameters(SeekParameters.EXACT)
        return player
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("vibe", Context.MODE_PRIVATE)
        crossMs = prefs.getLong("cross", DEFAULT_CROSS_MS)
        pauseFadeOn = prefs.getBoolean("pfade", true)
        VibeShared.halal = prefs.getBoolean("halal", false)
        latencyMs = prefs.getLong("xlat", DEFAULT_LATENCY_MS).coerceIn(80L, 900L)
        autoOn = prefs.getBoolean("automix", false)
        autoMs = prefs.getInt("automixSec", 8).coerceIn(2, 12) * 1000L
        autoMix = AutoMix(applicationContext)
        eqJson = prefs.getString("eq", "") ?: ""
        Stats.init(applicationContext)
        val player = buildPlayer(true)
        // Listening time is accumulated in 5 s steps while audio really plays, then committed as a play.
        val statsTick = object : Runnable {
            private var last = 0L
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val delta = if (last == 0L) 0L else now - last
                last = now
                try {
                    if (player.isPlaying) {
                        val item = player.currentMediaItem
                        val md = item?.mediaMetadata
                        Stats.tick(
                            item?.mediaId ?: "",
                            md?.title?.toString() ?: "",
                            md?.artist?.toString() ?: "",
                            md?.albumTitle?.toString() ?: "",
                            delta
                        )
                    } else if (delta > 0) {
                        Stats.endTrack()
                        last = 0L
                    }
                } catch (_: Throwable) {
                }
                handler.postDelayed(this, 5000)
            }
        }
        handler.postDelayed(statsTick, 5000)
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady &&
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                    VibeShared.sleepEot
                ) {
                    VibeShared.sleepEot = false
                    player.pauseAtEndOfMediaItems = false
                }
                if (!playWhenReady && fading) endFade()
            }

            // Phone call / assistant / other app took focus: stop the outgoing tail too, it has no focus handling.
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    if (fading) endFade() else releaseTail()
                } else if (!fading) {
                    inLevel = 1f
                    updateVolume()
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                session?.setCustomLayout(customLayout(player))
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                session?.setCustomLayout(customLayout(player))
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                VibeMulti.setPlaying(isPlaying)
                if (isPlaying) {
                    try {
                        val tr = VibeShared.trimOf(player.currentMediaItem?.mediaId)
                        if (tr != null) {
                            val pos = player.currentPosition
                            if (pos < tr[0] - 300L || pos > tr[1] - 200L) player.seekTo(tr[0])
                        }
                    } catch (_: Throwable) {
                    }
                }
                pushWidget(player)
                if (isPlaying) startBar() else stopBar()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                pushWidget(player)
            }

            override fun onPlayerError(error: PlaybackException) {
                recover(error)
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                setupEffects()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) retries = 0
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                try {
                    Stats.endTrack()
                } catch (_: Throwable) {
                }
                if (fading && phase == PH_HOLD) incomingSwitched = true
                if (!fading && tailFor != null && mediaItem?.mediaId != tailFor) releaseTail()
                pushWidget(player)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (fading && phase == PH_HOLD && reason == Player.DISCONTINUITY_REASON_SEEK) incomingSwitched = true
            }
        })
        exo = player
        setupEffects()
        VibeMulti.init(this)
        VibeMulti.setPlaying(player.isPlaying)
        applyMulti(prefs.getString("multi", "") ?: "")
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = reapplyMulti()
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = reapplyMulti()
            }, handler)
        } catch (_: Throwable) {
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId("vibe_playback")
                .setChannelName(R.string.notif_channel)
                .build()
                .also { it.setSmallIcon(R.drawable.ic_stat_vibe) }
        )
        session = MediaSession.Builder(this, FadePlayer(player))
            .setCallback(callback)
            .setBitmapLoader(ArtBitmapLoader(this))
            .setSessionActivity(open)
            .build()
        session?.setCustomLayout(customLayout(player))
        pushWidget(player)
        VibeShared.refresh = {
            handler.post {
                try {
                    VibeWidget.update(this)
                    session?.let { it.player = it.player }
                } catch (_: Exception) {
                }
            }
        }
        handler.post(crossTick)
        handler.postDelayed(trimTick, 1000L)
        registerNetwork()
    }

    // Local files do not need a network, but content from cloud providers can. Remember that a network
    // error happened and resume from the same position once the connection is back.
    private fun registerNetwork() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handler.post { if (!dead && waitingNet) { waitingNet = false; retries = 0; retryPlayback() } }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (_: Exception) {
            netCb = null
        }
    }

    private fun unregisterNetwork() {
        val cb = netCb ?: return
        netCb = null
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun recover(error: PlaybackException) {
        if (!VibeShared.recoverable(error.errorCode)) return
        endFadeSafe()
        val net = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        if (net) {
            waitingNet = true
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - retryAt > 30_000L) retries = 0
        retryAt = now
        if (++retries > 3) return
        handler.postDelayed({ if (!dead) retryPlayback() }, 400L * retries)
    }

    private fun retryPlayback() {
        val p = exo ?: return
        try {
            if (p.playerError != null || p.playbackState == Player.STATE_IDLE) {
                val pos = p.currentPosition
                p.seekTo(p.currentMediaItemIndex, pos)
                p.prepare()
            }
        } catch (_: Exception) {
        }
    }

    private fun endFadeSafe() {
        try { if (fading) endFade() else releaseTail() } catch (_: Exception) {}
    }

    private fun setAutoMix(on: Boolean, seconds: Int) {
        autoOn = on
        autoMs = seconds.coerceIn(2, 12) * 1000L
        getSharedPreferences("vibe", Context.MODE_PRIVATE).edit()
            .putBoolean("automix", on).putInt("automixSec", seconds.coerceIn(2, 12)).apply()
        if (!on && crossMs <= 0L) endFadeSafe()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Extra notification / media-control buttons: shuffle and repeat, drawn dimmed when off. */
    private fun customLayout(p: Player): ImmutableList<CommandButton> {
        val shuffle = CommandButton.Builder()
            .setDisplayName("Shuffle")
            .setIconResId(if (p.shuffleModeEnabled) R.drawable.ic_n_shuffle_on else R.drawable.ic_n_shuffle)
            .setSessionCommand(SessionCommand(ACTION_SHUF, Bundle.EMPTY))
            .build()
        val repeat = CommandButton.Builder()
            .setDisplayName("Repeat")
            .setIconResId(
                when (p.repeatMode) {
                    Player.REPEAT_MODE_ALL -> R.drawable.ic_n_repeat_all
                    Player.REPEAT_MODE_ONE -> R.drawable.ic_n_repeat_one
                    else -> R.drawable.ic_n_repeat
                }
            )
            .setSessionCommand(SessionCommand(ACTION_REP, Bundle.EMPTY))
            .build()
        return ImmutableList.of(shuffle, repeat)
    }

    /**
     * Moves the widget's progress bar and lyric line once a second while something is playing. It reschedules
     * itself only while the player is playing, so a paused or finished session costs nothing.
     */
    private val barTick = object : Runnable {
        override fun run() {
            val p = session?.player ?: return
            try {
                if (!p.isPlaying) return
                val tr = VibeShared.trimOf(p.currentMediaItem?.mediaId)
                val pos = if (tr != null) (p.currentPosition - tr[0]).coerceAtLeast(0L) else p.currentPosition.coerceAtLeast(0L)
                val dur = if (tr != null) tr[1] - tr[0] else p.duration.coerceAtLeast(0L)
                VibeWidget.tick(this@PlaybackService, pos, dur)
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, 1000L)
        }
    }

    /**
     * Holds playback inside the song's trim: pulls the position back if it starts outside, and moves on at the end,
     * respecting repeat-one. Cheap: it does nothing at all while no song has a trim.
     */
    private val trimTick = object : Runnable {
        override fun run() {
            val p = session?.player
            try {
                if (p != null && p.isPlaying) {
                    val tr = VibeShared.trimOf(p.currentMediaItem?.mediaId)
                    if (tr != null) {
                        val pos = p.currentPosition
                        when {
                            pos < tr[0] - 300L -> p.seekTo(tr[0])
                            pos > tr[1] - 200L -> {
                                if (p.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) p.seekTo(tr[0])
                                else p.seekToNextMediaItem()
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, if (VibeShared.trims.isEmpty()) 2000L else 250L)
        }
    }

    private fun startBar() {
        handler.removeCallbacks(barTick)
        handler.postDelayed(barTick, 1000L)
    }

    private fun stopBar() {
        handler.removeCallbacks(barTick)
    }

    /** Remember what is playing for the home-screen widget and redraw it. */
    private fun pushWidget(p: Player) {
        try {
            val md = p.mediaMetadata
            VibeWidget.save(
                this,
                p.currentMediaItem?.mediaId ?: "",
                md.title?.toString() ?: "",
                md.artist?.toString() ?: "",
                p.isPlaying,
                VibeShared.trimOf(p.currentMediaItem?.mediaId)?.let { (p.currentPosition - it[0]).coerceAtLeast(0L) }
                    ?: p.currentPosition.coerceAtLeast(0L),
                VibeShared.trimOf(p.currentMediaItem?.mediaId)?.let { it[1] - it[0] }
                    ?: p.duration.coerceAtLeast(0L)
            )
            VibeWidget.saveCover(this, p.currentMediaItem?.mediaId ?: "")
            VibeWidget.update(this)
            startBar()
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = session?.player
        if (p != null) {
            when (intent?.action) {
                VibeWidget.ACT_TOGGLE -> if (p.isPlaying) p.pause() else p.play()
                VibeWidget.ACT_NEXT -> p.seekToNext()
                VibeWidget.ACT_PREV -> p.seekToPrevious()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = exo
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        try {
            Stats.endTrack()
            Stats.flush()
        } catch (_: Throwable) {
        }
        dead = true
        unregisterNetwork()
        autoMix?.release()
        autoMix = null
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacks(sleepRunnable)
        handler.removeCallbacks(sleepStep)
        handler.removeCallbacks(crossTick)
        handler.removeCallbacks(rampStep)
        fading = false
        releaseTail()
        releaseEffects()
        VibeShared.sleepEnd = 0L
        VibeShared.sleepEot = false
        VibeShared.refresh = null
        session?.let {
            it.player.release()
            it.release()
        }
        session = null
        exo = null
        super.onDestroy()
    }

    // ---- Equalizer / bass boost / virtualizer, attached to the player's audio session ----
    private fun setupEffects() {
        val p = exo ?: return
        val sid = p.audioSessionId
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return
        if (sid == fxSession && eq != null) return
        releaseEffects()
        fxSession = sid
        try { eq = Equalizer(0, sid) } catch (_: Throwable) { eq = null }
        try { bassFx = BassBoost(0, sid) } catch (_: Throwable) { bassFx = null }
        try { virtFx = Virtualizer(0, sid) } catch (_: Throwable) { virtFx = null }
        publishEqInfo()
        applyEq()
    }

    private fun releaseEffects() {
        try { eq?.release() } catch (_: Throwable) {}
        try { bassFx?.release() } catch (_: Throwable) {}
        try { virtFx?.release() } catch (_: Throwable) {}
        eq = null
        bassFx = null
        virtFx = null
        fxSession = -1
    }

    private fun publishEqInfo() {
        val e = eq
        if (e == null) {
            VibeShared.eqInfo = "{\"ok\":false}"
            return
        }
        try {
            val o = JSONObject()
            val n = e.numberOfBands.toInt()
            val range = e.bandLevelRange
            val freqs = JSONArray()
            for (i in 0 until n) freqs.put(e.getCenterFreq(i.toShort()))
            o.put("ok", true)
            o.put("n", n)
            o.put("min", range[0].toInt())
            o.put("max", range[1].toInt())
            o.put("freqs", freqs)
            o.put("bass", bassFx?.strengthSupported == true)
            o.put("virt", virtFx?.strengthSupported == true)
            VibeShared.eqInfo = o.toString()
        } catch (_: Throwable) {
            VibeShared.eqInfo = "{\"ok\":false}"
        }
    }

    private var multiJson = ""

    /** Main device goes to the player, the second one to the copy track (see VibeMulti). */
    private fun applyMulti(json: String) {
        multiJson = json
        if (json.isEmpty()) return
        VibeMulti.configure(json)
        reapplyMainDevice()
    }

    private fun reapplyMulti() {
        if (dead || multiJson.isEmpty()) return
        VibeMulti.configure(multiJson)
        reapplyMainDevice()
    }

    private fun reapplyMainDevice() {
        try {
            val dev = if (VibeMulti.on) VibeMulti.find(this, VibeMulti.priKey) else null
            exo?.setPreferredAudioDevice(dev)
        } catch (_: Throwable) {
        }
    }

    private fun setEq(json: String) {
        eqJson = json
        getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putString("eq", json).apply()
        applyEq()
    }

    private fun applyEq() {
        val o = try { JSONObject(eqJson) } catch (_: Exception) { JSONObject() }
        val on = o.optBoolean("on", false)
        val bassLevel = o.optInt("bass", 0).coerceIn(0, 1000)
        val virtLevel = o.optInt("virt", 0).coerceIn(0, 1000)
        eq?.let { e ->
            try {
                val range = e.bandLevelRange
                val bands = o.optJSONArray("bands")
                val n = e.numberOfBands.toInt()
                for (i in 0 until n) {
                    val v = if (bands != null && i < bands.length()) bands.optInt(i, 0) else 0
                    e.setBandLevel(i.toShort(), v.coerceIn(range[0].toInt(), range[1].toInt()).toShort())
                }
                e.setEnabled(on)
            } catch (_: Throwable) {
            }
        }
        bassFx?.let { b ->
            try {
                if (b.strengthSupported) b.setStrength(bassLevel.toShort())
                b.setEnabled(on && bassLevel > 0)
            } catch (_: Throwable) {
            }
        }
        virtFx?.let { v ->
            try {
                if (v.strengthSupported) v.setStrength(virtLevel.toShort())
                v.setEnabled(on && virtLevel > 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun updateVolume() {
        exo?.volume = (sleepLevel * inLevel * pauseLevel).coerceIn(0f, 1f)
        VibeMulti.gain = (sleepLevel * inLevel * pauseLevel).coerceIn(0f, 1f)
        tail?.volume = (tailLevel * pauseLevel).coerceIn(0f, 1f)
    }

    private fun startRamp(from: Float, to: Float, fullMs: Long) {
        handler.removeCallbacks(rampStep)
        rampFrom = from
        rampTo = to
        rampMs = (fullMs * kotlin.math.abs(to - from)).toLong().coerceAtLeast(60L)
        rampStart = SystemClock.uptimeMillis()
        pauseLevel = from
        updateVolume()
        handler.post(rampStep)
    }

    private fun fadeIn() {
        val p = exo ?: return
        val wasPausing = rampPausing
        rampPausing = false
        val playingNow = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        if (!pauseFadeOn) {
            handler.removeCallbacks(rampStep)
            pauseLevel = 1f
            updateVolume()
            p.play()
            return
        }
        if (playingNow && !wasPausing) {
            p.play()
            return
        }
        val from = if (wasPausing) pauseLevel else 0f
        pauseLevel = from
        updateVolume()
        p.play()
        startRamp(from, 1f, FADE_IN_MS)
    }

    private fun fadeOut() {
        val p = exo ?: return
        val active = p.playWhenReady && p.isPlaying
        if (!pauseFadeOn || !active) {
            handler.removeCallbacks(rampStep)
            rampPausing = false
            pauseLevel = 1f
            updateVolume()
            p.pause()
            return
        }
        if (rampPausing) return
        rampPausing = true
        startRamp(pauseLevel, 0f, FADE_OUT_MS)
    }

    private fun setPauseFade(on: Boolean) {
        pauseFadeOn = on
        getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putBoolean("pfade", on).apply()
    }

    private fun setSleep(minutes: Int, endOfTrack: Boolean) {
        handler.removeCallbacks(sleepRunnable)
        handler.removeCallbacks(sleepStep)
        sleepLevel = 1f
        updateVolume()
        exo?.pauseAtEndOfMediaItems = false
        VibeShared.sleepEnd = 0L
        VibeShared.sleepEot = false
        if (endOfTrack) {
            exo?.pauseAtEndOfMediaItems = true
            VibeShared.sleepEot = true
        } else if (minutes > 0) {
            val ms = minutes * 60_000L
            VibeShared.sleepEnd = System.currentTimeMillis() + ms
            handler.postDelayed(sleepRunnable, (ms - SLEEP_FADE_MS).coerceAtLeast(0L))
        }
    }

    private fun setCross(seconds: Int) {
        crossMs = seconds.coerceIn(0, 12) * 1000L
        getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putLong("cross", crossMs).apply()
        if (crossMs <= 0L && !autoOn) {
            if (fading) endFade() else releaseTail()
        }
    }

    private fun tickCross() {
        val p = exo ?: return
        if (fading) {
            stepFade(p)
            return
        }
        val cur = p.currentMediaItem
        val am = autoMix
        if (autoOn && am != null && cur != null && p.hasNextMediaItem()) {
            am.prefetch(cur)
            val ni = p.nextMediaItemIndex
            if (ni != C.INDEX_UNSET) {
                val nxt = p.getMediaItemAt(ni)
                am.prefetch(nxt)
                val nd = Library.songs[nxt.mediaId]?.duration ?: 0L
                curCross = am.plan(am.info(cur.mediaId), am.info(nxt.mediaId), p.duration, nd, autoMs)
            } else curCross = autoMs
        } else {
            curCross = crossMs
        }
        if (curCross <= 0L || cur == null || !p.isPlaying || p.repeatMode == Player.REPEAT_MODE_ONE ||
            p.pauseAtEndOfMediaItems || !p.hasNextMediaItem()
        ) {
            releaseTail()
            return
        }
        if (tailSkip != null && tailSkip != cur.mediaId) tailSkip = null
        if (tailSkip == cur.mediaId) return
        val dur = p.duration
        if (dur == C.TIME_UNSET || dur < curCross * 2 + 4000L) {
            releaseTail()
            return
        }
        val speed = p.playbackParameters.speed
        val total = ((curCross + latencyMs + MICRO_MS) * speed).toLong()
        val pos = p.currentPosition
        val remaining = dur - pos
        if (remaining > total + WARM_MS + PREP_MS) {
            if (tailFor != null) releaseTail()
            return
        }
        val warmAt = dur - total - WARM_MS
        if (tailFor != cur.mediaId) {
            prepareTail(cur, maxOf(warmAt, pos))
            return
        }
        val t = tail ?: return
        if (!warm) {
            if (tailReady && pos >= warmAt) startWarm(t)
            return
        }
        if (t.playbackState == Player.STATE_ENDED) {
            releaseTail()
            return
        }
        val delta = t.currentPosition - pos
        if (abs(delta) > 2500L) {
            releaseTail()
            return
        }
        val now = SystemClock.uptimeMillis()
        val synced = abs(delta) <= SYNC_TOL_MS
        if (!synced && syncTries < MAX_SYNC && now - lastSyncAt > 350L &&
            t.playbackState == Player.STATE_READY && t.isPlaying
        ) {
            syncBias -= delta
            syncTries++
            lastSyncAt = now
            t.seekTo((pos + syncBias).coerceAtLeast(0L))
        }
        if (remaining <= total) {
            if (abs(delta) <= LOOSE_TOL_MS && t.isPlaying) {
                startHandoff(dur, speed)
            } else {
                tailSkip = cur.mediaId
                releaseTail()
            }
        }
    }

    private fun prepareTail(item: MediaItem, startPos: Long) {
        releaseTail()
        val t = buildPlayer(false)
        // Same audio session as the main player: the equalizer then also processes the fading tail.
        exo?.audioSessionId?.let { sid ->
            if (sid != C.AUDIO_SESSION_ID_UNSET && sid != 0) t.setAudioSessionId(sid)
        }
        t.playbackParameters = exo?.playbackParameters ?: t.playbackParameters
        t.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && tail === t) tailReady = true
            }
        })
        t.setMediaItem(item)
        t.seekTo(startPos.coerceAtLeast(0L))
        tailLevel = 0f
        t.volume = 0f
        t.playWhenReady = false
        t.prepare()
        tail = t
        tailFor = item.mediaId
        tailReady = false
        warm = false
    }

    // The outgoing tail starts playing silently, a little early, so its audio pipeline is warm
    // and locked to the main player. Starting it cold at the moment of the fade caused a gap.
    private fun startWarm(t: ExoPlayer) {
        warm = true
        syncBias = 0L
        syncTries = 0
        lastSyncAt = SystemClock.uptimeMillis()
        tailLevel = 0f
        updateVolume()
        t.playWhenReady = true
    }

    // Schedule: the outgoing song starts fading exactly crossMs before its end (fadeAtPos).
    // The next song is started latencyMs earlier (muted) so that its first sample lands
    // right when the fade begins: fade-out and fade-in start at the same instant.
    private fun startHandoff(dur: Long, speed: Float) {
        fadeAtPos = dur - (curCross * speed).toLong()
        fading = true
        phase = PH_MICRO
        phaseStart = SystemClock.uptimeMillis()
        incomingSwitched = false
        latMeasured = false
    }

    private fun measureLatency(p: ExoPlayer, now: Long) {
        if (latMeasured || !incomingSwitched || p.playbackState != Player.STATE_READY || !p.isPlaying) return
        latMeasured = true
        val m = (now - seekAt).coerceIn(80L, 900L)
        latencyMs = ((latencyMs * 2 + m) / 3).coerceIn(80L, 900L)
        getSharedPreferences("vibe", Context.MODE_PRIVATE).edit().putLong("xlat", latencyMs).apply()
    }

    private fun stepFade(p: ExoPlayer) {
        val t = tail
        if (t == null) {
            endFade()
            return
        }
        val now = SystemClock.uptimeMillis()
        when (phase) {
            PH_MICRO -> {
                // very short linear swap main -> tail while both play the same audio
                val f = ((now - phaseStart).toFloat() / MICRO_MS.toFloat()).coerceIn(0f, 1f)
                inLevel = 1f - f
                tailLevel = f
                updateVolume()
                if (f >= 1f) {
                    inLevel = 0f
                    tailLevel = 1f
                    updateVolume()
                    phase = PH_HOLD
                    phaseStart = now
                    seekAt = now
                    incomingSwitched = false
                    VibeShared.autoAt = now
                    p.seekToNextMediaItem()
                }
            }
            PH_HOLD -> {
                // tail plays at full volume while the next song spins up (muted)
                if (t.playbackState == Player.STATE_ENDED) {
                    endFade()
                    return
                }
                measureLatency(p, now)
                if (t.currentPosition >= fadeAtPos) phase = PH_FADE
            }
            PH_FADE -> {
                // equal-power crossfade driven by the outgoing song's own position,
                // so it finishes exactly when that song ends
                measureLatency(p, now)
                val td = t.duration
                val span = (if (td == C.TIME_UNSET) curCross else td - fadeAtPos).coerceAtLeast(250L)
                val f = ((t.currentPosition - fadeAtPos).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                val angle = f * (Math.PI.toFloat() / 2f)
                inLevel = sin(angle)
                tailLevel = cos(angle)
                updateVolume()
                if (f >= 1f || t.playbackState == Player.STATE_ENDED) endFade()
            }
            else -> endFade()
        }
    }

    private fun endFade() {
        fading = false
        phase = PH_NONE
        inLevel = 1f
        updateVolume()
        releaseTail()
    }

    private fun releaseTail() {
        val t = tail
        tail = null
        tailReady = false
        tailFor = null
        warm = false
        if (t != null) {
            try {
                t.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val ACTION_SLEEP = "vibe.sleep"
        const val ACTION_XFADE = "vibe.xfade"
        const val ACTION_PFADE = "vibe.pfade"
        const val ACTION_AUTOMIX = "vibe.automix"
        const val ACTION_EQ = "vibe.eq"
        const val ACTION_MULTI = "vibe.multi"
        const val ACTION_SHUF = "vibe.shuf"
        const val ACTION_REP = "vibe.rep"
        private const val DEFAULT_CROSS_MS = 5000L
        private const val FADE_OUT_MS = 380L
        private const val FADE_IN_MS = 520L
        private const val SLEEP_FADE_MS = 4000L
        private const val SLEEP_STEPS = 40
        private const val PREP_MS = 3000L
        private const val WARM_MS = 1200L
        private const val DEFAULT_LATENCY_MS = 300L
        private const val MICRO_MS = 100L
        private const val SYNC_TOL_MS = 25L
        private const val LOOSE_TOL_MS = 80L
        private const val MAX_SYNC = 4
        private const val PH_NONE = 0
        private const val PH_MICRO = 1
        private const val PH_HOLD = 2
        private const val PH_FADE = 3
    }
}
