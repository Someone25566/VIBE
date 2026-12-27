package com.vibe.music

import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.RingtoneManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.webkit.WebViewAssetLoader
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.RejectedExecutionException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

@OptIn(UnstableApi::class)
class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = ArrayList<(MediaController) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var pageReady = false
    private var pendingOpen: String? = null
    private var skipLock = false
    private var pendingPlayId: String? = null
    private var pendingTone: Pair<Uri, Int>? = null
    private var insetTop = 0f
    private var insetBottom = 0f
    private var insetIme = 0f
    private var visible = false
    private var lastQueue = ""
    private var bars: WindowInsetsControllerCompat? = null
    private var pendingDelete: List<String> = emptyList()
    private val legacyQueue = ArrayDeque<Song>()
    private var legacyDeleted = ArrayList<String>()
    private var legacyCurrent: Song? = null
    @Volatile private var destroyed = false
    private var bgVersion = 0L
    private var pendingCoverPid: String? = null
    private var pendingIcon: String? = null
    private var syncClient: SyncClient? = null
    private var shareServer: ShareServer? = null

    private val audioPermission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private val ticker = object : Runnable {
        override fun run() {
            if (!visible) return
            pushState()
            main.postDelayed(this, 500)
        }
    }

    private val libraryDebounce = Runnable { call("onLibraryChanged") }

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(libraryDebounce)
            main.postDelayed(libraryDebounce, 1500)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            pushQueue()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val byCrossfade = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                SystemClock.uptimeMillis() - VibeShared.autoAt < 4000L
            val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || byCrossfade
            if (byCrossfade) VibeShared.autoAt = 0L
            if (auto && visible && mediaItem != null) call("onAutoNext", JSONObject.quote(mediaItem.mediaId))
            pushState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            pushState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            pushState()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            pushState()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            pushState()
        }

        override fun onPlayerError(error: PlaybackException) {
            // Output switches and network blips are recovered inside the service; do not skip the song.
            if (VibeShared.recoverable(error.errorCode)) return
            call("toast", JSONObject.quote(error.errorCodeName))
            controller?.let {
                if (it.hasNextMediaItem()) {
                    it.seekToNextMediaItem()
                    it.prepare()
                    it.play()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    logLine(
                        "CRASH " + t.name + ": " + e.javaClass.name + ": " + e.message + "\n" +
                            e.stackTrace.take(20).joinToString("\n")
                    )
                } catch (_: Throwable) {
                }
                if (prev != null) prev.uncaughtException(t, e)
                else android.os.Process.killProcess(android.os.Process.myPid())
            }
        } catch (_: Throwable) {
        }
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/art/", WebViewAssetLoader.PathHandler { path -> artResponse(path) })
            .addPathHandler("/bg/", WebViewAssetLoader.PathHandler { _ -> bgResponse() })
            .addPathHandler("/plcover/", WebViewAssetLoader.PathHandler { path -> coverResponse(path) })
            .build()

        webView = WebView(this)
        webView.setBackgroundColor(0xFF07080D.toInt())
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isLongClickable = false
        webView.setOnLongClickListener { true }
        webView.isHapticFeedbackEnabled = false
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.setSupportZoom(false)
        webView.settings.textZoom = 100
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            // The WebView renderer can be killed (memory pressure during a call, network stack restart).
            // Without this handler the whole app dies with it. Reload the page instead.
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                if (destroyed) return true
                pageReady = false
                lastQueue = ""
                main.post {
                    if (!destroyed) {
                        try {
                            view.loadUrl("https://$HOST/assets/index.html")
                        } catch (_: Exception) {
                        }
                    }
                }
                return true
            }
        }
        webView.addJavascriptInterface(Bridge(), "Vibe")
        setContentView(webView)
        initLock()

        ViewCompat.setOnApplyWindowInsetsListener(webView) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val d = resources.displayMetrics.density
            insetTop = bars.top / d
            insetBottom = bars.bottom / d
            insetIme = maxOf(0f, (ime.bottom - bars.bottom) / d)
            pushInsets()
            WindowInsetsCompat.CONSUMED
        }
        bars = WindowInsetsControllerCompat(window, webView)
        val saved = getSharedPreferences("vibe", MODE_PRIVATE)
        paintBars(saved.getString("bg", "#07080d") ?: "#07080d", saved.getBoolean("light", false))

        contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
        requestAll()
        webView.loadUrl("https://$HOST/assets/index.html")
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (lockOn && !locked && !skipLock && leftAt > 0L && SystemClock.elapsedRealtime() - leftAt >= lockDelay) locked = true
        if (watchCap) registerCapture()
        connectController()
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    private fun connectController() {
        if (destroyed || controller != null || controllerFuture != null) return
        try {
            val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
            val future = MediaController.Builder(this, token)
                .setListener(object : MediaController.Listener {
                    // The service can be killed or restarted (phone call, memory pressure): reconnect.
                    override fun onDisconnected(controller: MediaController) {
                        main.post {
                            if (destroyed) return@post
                            this@MainActivity.controller?.removeListener(playerListener)
                            this@MainActivity.controller = null
                            controllerFuture = null
                            if (visible) connectController()
                        }
                    }
                })
                .buildAsync()
            controllerFuture = future
            future.addListener({
                try {
                    val c = future.get()
                    if (destroyed) {
                        MediaController.releaseFuture(future)
                        return@addListener
                    }
                    controller = c
                    c.addListener(playerListener)
                    val queued = ArrayList(pending)
                    pending.clear()
                    queued.forEach { it(c) }
                    lastQueue = ""
                    pushQueue()
                    pushState()
                } catch (_: Exception) {
                    controllerFuture = null
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (_: Exception) {
            controllerFuture = null
        }
    }

    override fun onResume() {
        super.onResume()
        if (lockOn && locked) {
            showLock()
            if (!authBusy) lockView.post { promptUnlock() }
        } else if (lockView.visibility == View.VISIBLE) {
            hideLock()
        }
        val p = pendingTone
        if (p != null) {
            pendingTone = null
            if (Settings.System.canWrite(this)) {
                toneResult(if (applyTone(p.first, p.second)) "set" else "fail")
            } else {
                toneResult("needsperm")
            }
        }
    }

    // ---- Info guard "on capture" ----
    private var watchCap = false
    private var watchVol = true
    private var recCb: java.util.function.Consumer<Int>? = null

    private fun registerCapture() {
        if (Build.VERSION.SDK_INT < 35 || recCb != null) return
        try {
            val cb = java.util.function.Consumer<Int> { st ->
                call("onCapture", if (st == WindowManager.SCREEN_RECORDING_STATE_VISIBLE) "true" else "false")
            }
            val initial = windowManager.addScreenRecordingCallback(mainExecutor, cb)
            recCb = cb
            call("onCapture", if (initial == WindowManager.SCREEN_RECORDING_STATE_VISIBLE) "true" else "false")
        } catch (_: Throwable) {
            recCb = null
        }
    }

    private fun unregisterCapture() {
        val cb = recCb ?: return
        recCb = null
        try {
            windowManager.removeScreenRecordingCallback(cb)
        } catch (_: Throwable) {
        }
    }

    // The screenshot chord (Power + Volume down) reaches the app as a Volume-down press a moment before the
    // capture happens, so the page is told to hide its info right away. The key is never consumed.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (watchCap && watchVol && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            call("onCaptureHint", "")
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- App lock: fingerprint / face / device PIN-pattern-password ----
    private var lockOn = false
    private var lockDelay = 0L
    private var locked = false
    private var leftAt = 0L
    private var authBusy = false
    private var authCancel: CancellationSignal? = null
    private var pendingAuth: ((Boolean) -> Unit)? = null
    private lateinit var lockView: LinearLayout
    private lateinit var lockTitleTv: TextView
    private lateinit var lockHintTv: TextView
    private lateinit var lockBtn: Button

    private fun deviceLockAvailable(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 30) {
            getSystemService(BiometricManager::class.java).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            getSystemService(KeyguardManager::class.java).isDeviceSecure
        }
    } catch (_: Throwable) {
        false
    }

    private fun lockPrompt(): String =
        getSharedPreferences("vibe", MODE_PRIVATE).getString("lockP", "")?.takeIf { it.isNotBlank() } ?: "Unlock VIBE"

    private fun initLock() {
        val sp = getSharedPreferences("vibe", MODE_PRIVATE)
        lockOn = sp.getBoolean("lock", false) && deviceLockAvailable()
        lockDelay = sp.getLong("lockDelay", 0L)
        val d = resources.displayMetrics.density
        lockView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF07080D.toInt())
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            val pad = (28 * d).toInt()
            setPadding(pad, pad, pad, pad)
        }
        lockTitleTv = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        lockHintTv = TextView(this).apply {
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, (8 * d).toInt(), 0, (28 * d).toInt())
        }
        lockBtn = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            setOnClickListener { promptUnlock() }
        }
        lockView.addView(lockTitleTv)
        lockView.addView(lockHintTv)
        lockView.addView(lockBtn, LinearLayout.LayoutParams((220 * d).toInt(), (52 * d).toInt()))
        addContentView(lockView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyLockText()
        if (lockOn) {
            locked = true
            showLock()
        }
    }

    private fun applyLockText() {
        val sp = getSharedPreferences("vibe", MODE_PRIVATE)
        lockTitleTv.text = sp.getString("lockT", "")?.takeIf { it.isNotBlank() } ?: "VIBE is locked"
        lockHintTv.text = sp.getString("lockH", "")?.takeIf { it.isNotBlank() } ?: "Unlock to continue"
        lockBtn.text = sp.getString("lockB", "")?.takeIf { it.isNotBlank() } ?: "Unlock"
    }

    private fun showLock() {
        lockView.visibility = View.VISIBLE
        webView.visibility = View.INVISIBLE
    }

    private fun hideLock() {
        lockView.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun promptUnlock() {
        if (!lockOn || !locked) return
        authenticate(lockPrompt()) { ok ->
            if (ok) {
                locked = false
                leftAt = 0L
                hideLock()
            }
        }
    }

    private fun authenticate(title: String, done: (Boolean) -> Unit) {
        if (authBusy) return
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                authBusy = true
                val cancel = CancellationSignal()
                authCancel = cancel
                val prompt = BiometricPrompt.Builder(this)
                    .setTitle(title)
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()
                prompt.authenticate(cancel, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        authBusy = false
                        done(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        authBusy = false
                        done(false)
                    }
                })
            } else {
                val km = getSystemService(KeyguardManager::class.java)
                @Suppress("DEPRECATION")
                val intent = km.createConfirmDeviceCredentialIntent(title, null)
                if (intent == null) {
                    done(false)
                    return
                }
                authBusy = true
                pendingAuth = done
                @Suppress("DEPRECATION")
                startActivityForResult(intent, 205)
            }
        } catch (_: Throwable) {
            authBusy = false
            done(false)
        }
    }

    override fun onPause() {
        // The recents thumbnail must never show the library of a locked app.
        if (lockOn) showLock()
        super.onPause()
    }

    override fun onStop() {
        leftAt = SystemClock.elapsedRealtime()
        unregisterCapture()
        visible = false
        main.removeCallbacks(ticker)
        flushIcon()
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        shareServer?.stop()
        contentResolver.unregisterContentObserver(observer)
        main.removeCallbacks(libraryDebounce)
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        controllerFuture = null
        worker.shutdown()
        webView.removeJavascriptInterface("Vibe")
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (locked) {
            moveTaskToBack(true)
            return
        }
        webView.evaluateJavascript("window.VibeUI?VibeUI.back():false") { result ->
            if (result != "true") moveTaskToBack(true)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            call("onPermission", hasAudio().toString())
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 301) {
            val ids = pendingDelete
            pendingDelete = emptyList()
            if (resultCode == RESULT_OK) finishDelete(ids) else call("onDeleted", "[]")
        }
        if (requestCode == 302) {
            val s = legacyCurrent
            legacyCurrent = null
            if (resultCode == RESULT_OK && s != null) {
                try {
                    if (contentResolver.delete(s.uri, null, null) > 0) legacyDeleted.add(s.id)
                } catch (_: Exception) {
                }
                legacyStep()
            } else {
                legacyQueue.clear()
                finishDelete(legacyDeleted)
            }
        }
        if (requestCode == 203) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) importBackground(uri)
        }
        if (requestCode == 206) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    getSharedPreferences("vibe", MODE_PRIVATE).edit().putString("lyrTree", uri.toString()).apply()
                    call("onLyrFolder", JSONObject.quote("ok"))
                } catch (e: Exception) {
                    call("onLyrFolder", JSONObject.quote("fail:" + (e.message ?: "")))
                }
            } else {
                call("onLyrFolder", JSONObject.quote("cancel"))
            }
        }
        if (requestCode == 205) {
            authBusy = false
            val cb = pendingAuth
            pendingAuth = null
            cb?.invoke(resultCode == RESULT_OK)
        }
        if (requestCode == 204) {
            val pid = pendingCoverPid
            pendingCoverPid = null
            val uri = data?.data
            if (pid != null && resultCode == RESULT_OK && uri != null) importPlaylistCover(pid, uri)
        }
        if (requestCode == 202) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                bg {
                    val text = readLyrics(uri)
                    if (text == null) {
                        call("onLyricsFile", "null")
                    } else {
                        val q = JSONObject.quote(text).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                        call("onLyricsFile", q)
                    }
                }
            }
        }
        if (requestCode == 201 && resultCode == RESULT_OK && data != null) {
            val uris = ArrayList<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            }
            if (uris.isEmpty()) data.data?.let { uris.add(it) }
            bg {
                val added = Library.addExternal(this, uris)
                call("onPicked", added.toString())
            }
        }
    }

    private fun readLyrics(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { ins ->
            val b = ins.readBytes()
            if (b.isEmpty() || b.size > 2_000_000) null else decodeText(b)
        }
    } catch (_: Exception) {
        null
    }

    private fun decodeText(b: ByteArray): String {
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val off = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, off, b.size - off))
                .toString()
        } catch (_: Exception) {
            String(b, off, b.size - off, charset("windows-1256"))
        }
    }

    private fun requestDelete(ids: List<String>) {
        val list = ids.mapNotNull { Library.songs[it] }.filter { !it.external }
        if (list.isEmpty()) {
            call("onDeleted", "[]")
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createDeleteRequest(contentResolver, list.map { it.uri })
                pendingDelete = list.map { it.id }
                startIntentSenderForResult(request.intentSender, 301, null, 0, 0, 0)
            } catch (_: Exception) {
                call("onDeleted", "[]")
            }
        } else {
            legacyQueue.clear()
            legacyQueue.addAll(list)
            legacyDeleted = ArrayList()
            legacyStep()
        }
    }

    private fun legacyStep() {
        while (legacyQueue.isNotEmpty()) {
            val s = legacyQueue.removeFirst()
            try {
                if (contentResolver.delete(s.uri, null, null) > 0) legacyDeleted.add(s.id)
            } catch (e: RecoverableSecurityException) {
                legacyCurrent = s
                try {
                    startIntentSenderForResult(e.userAction.actionIntent.intentSender, 302, null, 0, 0, 0)
                    return
                } catch (_: Exception) {
                    legacyCurrent = null
                }
            } catch (_: Exception) {
            }
        }
        finishDelete(legacyDeleted)
    }

    private fun finishDelete(ids: List<String>) {
        val set = ids.toSet()
        ids.forEach { Library.songs.remove(it) }
        controller?.let { c ->
            var i = c.mediaItemCount - 1
            while (i >= 0) {
                if (c.getMediaItemAt(i).mediaId in set) c.removeMediaItem(i)
                i--
            }
        }
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        call("onDeleted", arr.toString())
    }

    private fun paintBars(color: String, light: Boolean) {
        try {
            val c = Color.parseColor(color)
            webView.setBackgroundColor(c)
            window.decorView.setBackgroundColor(c)
        } catch (_: Exception) {
        }
        bars?.isAppearanceLightStatusBars = light
        bars?.isAppearanceLightNavigationBars = light
    }

    private fun shareEntries(json: String): List<ShareServer.Entry> {
        val want = HashSet<String>()
        val ids = JSONArray(json)
        for (i in 0 until ids.length()) want.add(ids.getString(i))
        val out = ArrayList<ShareServer.Entry>()
        val all = Library.scan(this)
        for (i in 0 until all.length()) {
            val o = all.getJSONObject(i)
            if (o.getString("id") !in want) continue
            val name = o.optString("name")
            val size = o.optLong("size")
            if (name.isEmpty() || size <= 0L) continue
            out.add(ShareServer.Entry(Pairing.keyFor(name, size), name, size, Uri.parse(o.getString("uri"))))
        }
        return out
    }

    private fun startShare(json: String) {
        shareServer?.stop()
        shareServer = null
        Thread {
            try {
                val entries = shareEntries(json)
                if (entries.isEmpty()) {
                    call("onShareInfo", "{\"error\":\"empty\"}")
                    return@Thread
                }
                val server = ShareServer(this, entries) { state -> call("onShareState", state.toString()) }
                val info = server.start()
                if (info.has("error")) {
                    call("onShareInfo", info.toString())
                    return@Thread
                }
                shareServer = server
                call("onShareInfo", info.toString())
            } catch (_: Exception) {
                call("onShareInfo", "{\"error\":\"start\"}")
            }
        }.start()
    }

    private fun doShareSystem(json: String, title: String) {
        Thread {
            try {
                val entries = shareEntries(json)
                if (entries.isEmpty()) return@Thread
                if (entries.size > 100) {
                    call("onShareState", "{\"phase\":\"error\",\"err\":\"tooMany\"}")
                    return@Thread
                }
                runOnUiThread {
                    val intent: Intent
                    if (entries.size == 1) {
                        intent = Intent(Intent.ACTION_SEND)
                        intent.putExtra(Intent.EXTRA_STREAM, entries[0].uri)
                    } else {
                        intent = Intent(Intent.ACTION_SEND_MULTIPLE)
                        val uris = ArrayList<Uri>()
                        for (e in entries) uris.add(e.uri)
                        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    }
                    intent.type = "audio/*"
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(intent, title))
                }
            } catch (_: Exception) {
                call("onShareState", "{\"phase\":\"error\",\"err\":\"other\"}")
            }
        }.start()
    }

    private fun startSync(code: String) {
        syncClient?.cancel()
        val client = SyncClient(this) { state ->
            call("onSyncState", state.toString())
            if (state.optString("phase") == "done") {
                main.postDelayed({ call("onLibraryChanged") }, 900)
            }
        }
        syncClient = client
        Thread { client.run(code) }.start()
    }

    private fun scanSyncCode() {
        try {
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(this, options).startScan()
                .addOnSuccessListener { barcode ->
                    val value = barcode.rawValue
                    if (value != null) startSync(value)
                }
                .addOnFailureListener {
                    call("onSyncState", "{\"phase\":\"error\",\"err\":\"other\"}")
                }
        } catch (_: Exception) {
            call("onSyncState", "{\"phase\":\"error\",\"err\":\"other\"}")
        }
    }

    private fun flushIcon() {
        val alias = pendingIcon ?: return
        pendingIcon = null
        try {
            switchLauncherIcon(alias)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun launcherAliases(): List<String> {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS
        val info = if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            packageManager.getPackageInfo(packageName, flags)
        }
        return info.activities?.map { it.name }?.filter { it.startsWith(ICON_PREFIX) } ?: emptyList()
    }

    private fun aliasEnabled(name: String): Boolean =
        when (packageManager.getComponentEnabledSetting(ComponentName(packageName, name))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> name == ICON_DEFAULT
        }

    private fun switchLauncherIcon(alias: String) {
        val target = ICON_PREFIX.removeSuffix("Icon_") + alias
        val prefs = getSharedPreferences("vibe", MODE_PRIVATE)
        if (prefs.getString("icon", ICON_DEFAULT) == target && aliasEnabled(target)) return
        val names = launcherAliases()
        if (target !in names) return
        if (!aliasEnabled(target)) {
            packageManager.setComponentEnabledSetting(
                ComponentName(packageName, target),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }
        for (name in names) {
            if (name != target && aliasEnabled(name)) {
                packageManager.setComponentEnabledSetting(
                    ComponentName(packageName, name),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
        prefs.edit().putString("icon", target).apply()
    }

    private fun hasAudio(): Boolean =
        checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED

    private fun requestAll() {
        val need = ArrayList<String>()
        if (!hasAudio()) need.add(audioPermission)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 100)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra("playId")?.let { pid ->
            intent?.removeExtra("playId")
            if (pageReady) call("onPlayFav", JSONObject.quote(pid)) else pendingPlayId = pid
        }
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        bg {
            val song = Library.fromUri(this, uri) ?: return@bg
            Library.registerTransient(song)
            val json = song.toJson().toString()
            main.post {
                if (pageReady) call("onOpenExternal", json) else pendingOpen = json
            }
        }
    }

    private fun call(fn: String, args: String = "") {
        if (destroyed) return
        webView.post {
            if (!destroyed) {
                try {
                    webView.evaluateJavascript("window.VibeUI&&VibeUI.$fn($args)", null)
                } catch (_: Exception) {
                }
            }
        }
    }

    // The JS bridge can call in after onDestroy shut the executor down; never throw from there.
    private fun bg(block: () -> Unit) {
        if (destroyed) return
        try {
            worker.execute(block)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun bgFile() = File(filesDir, "bg.jpg")

    private fun bgResponse(): WebResourceResponse? {
        val f = bgFile()
        if (!f.exists()) return WebResourceResponse("image/jpeg", null, 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        return try {
            WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "no-store"), FileInputStream(f))
        } catch (_: Exception) {
            null
        }
    }

    // Downscale to at most 1600px on the long edge so a 50MP photo does not eat GPU memory.
    private fun importBackground(uri: Uri) {
        bg {
            var ok = false
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                if (longest > 0) {
                    var sample = 1
                    while (longest / (sample * 2) >= 1600) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    if (bmp != null) {
                        val tmp = File(filesDir, "bg.tmp")
                        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                        bmp.recycle()
                        ok = tmp.renameTo(bgFile())
                    }
                }
            } catch (_: Throwable) {
            }
            bgVersion = System.currentTimeMillis()
            call("onBackground", if (ok) bgVersion.toString() else "0")
        }
    }

    // ---- playlist cover images: one square JPEG per playlist in filesDir/plcovers ----
    private fun coverFile(pid: String): File {
        val dir = File(filesDir, "plcovers")
        dir.mkdirs()
        return File(dir, pid.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".jpg")
    }

    private fun coverResponse(path: String): WebResourceResponse? {
        val f = coverFile(Uri.decode(path).trim('/').removeSuffix(".jpg"))
        if (!f.exists()) return WebResourceResponse("image/jpeg", null, 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        return try {
            WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "no-store"), FileInputStream(f))
        } catch (_: Exception) {
            null
        }
    }

    // Centre-crop to a square and downscale to at most 900px so lists stay light.
    private fun importPlaylistCover(pid: String, uri: Uri) {
        bg {
            var version = 0L
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val shortest = minOf(bounds.outWidth, bounds.outHeight)
                if (shortest > 0) {
                    var sample = 1
                    while (shortest / (sample * 2) >= 900) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    if (bmp != null) {
                        val side = minOf(bmp.width, bmp.height)
                        val sq = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
                        val out = if (side > 900) Bitmap.createScaledBitmap(sq, 900, 900, true) else sq
                        val target = coverFile(pid)
                        val tmp = File(target.parentFile, target.name + ".tmp")
                        tmp.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                        if (out !== sq) out.recycle()
                        if (sq !== bmp) sq.recycle()
                        bmp.recycle()
                        if (tmp.renameTo(target)) version = System.currentTimeMillis()
                    }
                }
            } catch (_: Throwable) {
            }
            call("onPlCover", JSONObject.quote(pid) + "," + version)
        }
    }

    private fun pushInsets() {
        if (!pageReady) return
        call("setInsets", "$insetTop,$insetBottom,$insetIme")
    }

    private fun pushState() {
        val c = controller ?: return
        if (!pageReady) return
        val item = c.currentMediaItem
        val o = JSONObject()
        o.put("id", item?.mediaId ?: "")
        o.put("title", item?.mediaMetadata?.title?.toString() ?: "")
        o.put("artist", item?.mediaMetadata?.artist?.toString() ?: "")
        o.put(
            "playing",
            c.playWhenReady && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED
        )
        o.put("buffering", c.playbackState == Player.STATE_BUFFERING)
        o.put("pos", c.currentPosition)
        o.put("dur", if (c.duration == C.TIME_UNSET) 0L else c.duration)
        o.put("index", c.currentMediaItemIndex)
        o.put("count", c.mediaItemCount)
        o.put("shuffle", c.shuffleModeEnabled)
        o.put("repeat", c.repeatMode)
        o.put("speed", c.playbackParameters.speed.toDouble())
        o.put("sleepEnd", VibeShared.sleepEnd)
        o.put("sleepEot", VibeShared.sleepEot)
        call("onState", o.toString())
    }

    private fun pushQueue() {
        val c = controller ?: return
        if (!pageReady) return
        val arr = JSONArray()
        for (i in 0 until c.mediaItemCount) arr.put(c.getMediaItemAt(i).mediaId)
        val s = arr.toString()
        if (s == lastQueue) return
        lastQueue = s
        call("onQueue", s)
    }

    private fun withController(block: (MediaController) -> Unit) {
        val c = controller
        if (c != null) block(c) else pending.add(block)
    }

    private fun itemsFor(idsJson: String): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        try {
            val ids = JSONArray(idsJson)
            for (i in 0 until ids.length()) {
                Library.songs[ids.getString(i)]?.let { out.add(Library.mediaItem(it)) }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun artResponse(path: String): WebResourceResponse? {
        val id = Uri.decode(path).trim('/')
        val bytes = ArtLoader.bytes(this, id)
        return if (bytes != null) {
            WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                mapOf("Cache-Control" to "max-age=3600"),
                ByteArrayInputStream(bytes)
            )
        } else {
            WebResourceResponse("image/jpeg", null, 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    private fun toneResult(state: String) {
        call("onTone", JSONObject.quote(state))
    }

    private fun applyTone(uri: Uri, type: Int): Boolean {
        val target = when (type) {
            0 -> RingtoneManager.TYPE_RINGTONE
            1 -> RingtoneManager.TYPE_NOTIFICATION
            else -> RingtoneManager.TYPE_ALARM
        }
        return try {
            RingtoneManager.setActualDefaultRingtoneUri(this, target, uri)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun exportTone(id: String, startMs: Long, endMs: Long, type: Int, name: String, setDefault: Boolean) {
        val song = Library.songs[id]
        if (song == null || endMs - startMs < 500L) {
            toneResult("fail")
            return
        }
        val tmp = File(cacheDir, "tone_${System.currentTimeMillis()}.m4a")
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(endMs)
            .build()
        val item = MediaItem.Builder().setUri(song.uri).setClippingConfiguration(clip).build()
        val edited = EditedMediaItem.Builder(item).setRemoveVideo(true).build()
        val transformer = Transformer.Builder(this)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    bg { saveTone(tmp, name, type, setDefault) }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    tmp.delete()
                    toneResult("fail")
                }
            })
            .build()
        try {
            transformer.start(edited, tmp.absolutePath)
        } catch (_: Exception) {
            tmp.delete()
            toneResult("fail")
        }
    }

    private fun saveTone(file: File, name: String, type: Int, setDefault: Boolean) {
        try {
            val directory = when (type) {
                0 -> Environment.DIRECTORY_RINGTONES
                1 -> Environment.DIRECTORY_NOTIFICATIONS
                else -> Environment.DIRECTORY_ALARMS
            }
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifBlank { "VIBE tone" }
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "$safeName.m4a")
                put(MediaStore.Audio.Media.TITLE, safeName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, directory)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
                put(MediaStore.Audio.Media.IS_MUSIC, 0)
                put(MediaStore.Audio.Media.IS_RINGTONE, if (type == 0) 1 else 0)
                put(MediaStore.Audio.Media.IS_NOTIFICATION, if (type == 1) 1 else 0)
                put(MediaStore.Audio.Media.IS_ALARM, if (type == 2) 1 else 0)
            }
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, values)
            if (uri == null) {
                toneResult("fail")
                return
            }
            contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            file.delete()
            if (!setDefault) {
                toneResult("saved")
                return
            }
            main.post {
                if (Settings.System.canWrite(this)) {
                    toneResult(if (applyTone(uri, type)) "set" else "fail")
                } else {
                    pendingTone = Pair(uri, type)
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                    )
                    toneResult("needsperm")
                }
            }
        } catch (_: Exception) {
            file.delete()
            toneResult("fail")
        }
    }

    private fun logFile(): File {
        val dir = getExternalFilesDir(null) ?: filesDir
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "vibe-log.txt")
    }

    /** Appends one line to vibe-log.txt (kept under half a megabyte). Never throws. */
    private fun logLine(s: String) {
        try {
            val f = logFile()
            if (f.length() > 512 * 1024) f.delete()
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText(stamp + "  " + s + "\n")
        } catch (_: Throwable) {
        }
    }

    /** Builds the share card image, or the short video card, then opens the system share sheet. */
    // ---- lyrics beside the song: a .lrc in the same folder as the audio, on shared storage ----
    // Written through the folder the user picked once (SAF tree permission), so it survives an uninstall and any
    // other app can see it. No all-files permission is involved.

    private fun lyrTree(): Uri? {
        val s = getSharedPreferences("vibe", MODE_PRIVATE).getString("lyrTree", null) ?: return null
        return try {
            Uri.parse(s)
        } catch (_: Exception) {
            null
        }
    }

    private fun sidecarDir(song: Song): DocumentFile? {
        val tree = lyrTree() ?: return null
        val docId = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (_: Exception) {
            return null
        }
        val vol = docId.substringBefore(':', "")
        val root = docId.substringAfter(':', "")
        val p = song.path
        if (p.isBlank()) return null
        var rel = ""
        if (p.startsWith("/storage/emulated/0/")) {
            rel = p.removePrefix("/storage/emulated/0/")
        } else {
            val mm = Regex("/storage/([0-9A-Fa-f-]+)/").find(p)
            if (mm != null) {
                val id = mm.groupValues[1]
                if (vol.equals(id, true) || docId.startsWith(id, true)) rel = p.removePrefix(mm.value)
            }
        }
        if (rel.isBlank()) return null
        if (root.isNotBlank()) {
            if (!rel.startsWith("$root/")) return null
            rel = rel.removePrefix("$root/")
        }
        val parts = rel.split('/').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        var dir = DocumentFile.fromTreeUri(this, tree) ?: return null
        for (i in 0 until parts.size - 1) {
            val nx = dir.findFile(parts[i]) ?: return null
            if (!nx.isDirectory) return null
            dir = nx
        }
        return dir
    }

    private fun sidecarName(song: Song): String {
        val n = song.name.ifBlank { song.path.substringAfterLast('/') }
        return n.substringBeforeLast('.', n) + ".lrc"
    }

    private fun saveSidecar(song: Song, text: String): String {
        val dir = sidecarDir(song) ?: return "folder"
        val nm = sidecarName(song)
        val f = dir.findFile(nm) ?: dir.createFile("application/octet-stream", nm) ?: return "create"
        return try {
            contentResolver.openOutputStream(f.uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            "ok"
        } catch (e: Exception) {
            "write:" + (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun readSidecar(song: Song): String {
        val dir = sidecarDir(song) ?: return ""
        val f = dir.findFile(sidecarName(song)) ?: return ""
        return try {
            contentResolver.openInputStream(f.uri)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** Copy the finished clip into the phone's Movies folder, so it is still there after the share sheet. */
    private fun saveClipToDevice(f: File, name: String): String {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/VIBE")
                    put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return ""
                contentResolver.openOutputStream(uri)?.use { out ->
                    f.inputStream().use { it.copyTo(out) }
                }
                values.clear()
                values.put(android.provider.MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                "Movies/VIBE/$name"
            } else {
                val dir = File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES),
                    "VIBE"
                )
                if (!dir.exists()) dir.mkdirs()
                val dst = File(dir, name)
                f.inputStream().use { ins -> dst.outputStream().use { ins.copyTo(it) } }
                "Movies/VIBE/$name"
            }
        } catch (e: Exception) {
            ""
        }
    }

    private fun runShareCard(req: JSONObject, video: Boolean) {
        // Use the route the probe proved on this phone; empty means the probe has not run yet.
        if (ClipMaker.route.isEmpty()) {
            ClipMaker.route = getSharedPreferences("vibe", MODE_PRIVATE).getString("vRoute", "") ?: ""
        }
        val id = req.optString("id")
        val title = req.optString("title")
        val artist = req.optString("artist")
        val lyric = req.optString("lyric")
        val pos = req.optDouble("pos", 0.0).toLong()
        val dur = req.optDouble("dur", 0.0).toLong()
        val start = req.optDouble("start", pos.toDouble()).toLong().coerceAtLeast(0)
        val end = req.optDouble("end", (start + 15000).toDouble()).toLong()
        val art = try {
            ShareCard.decodeArt(ArtLoader.bytes(this, id), 900)
        } catch (_: Throwable) {
            null
        }
        val data = ShareCard.Data(title, artist, lyric, pos, dur, "", req.optBoolean("square", false))
        val outDir = File(cacheDir, "share").apply { if (!exists()) mkdirs() }
        if (!video) {
            try {
                val bmp = ShareCard.bitmap(art, data)
                val f = ShareCard.saveJpeg(
                    bmp, outDir, "VIBE-" + ShareCard.safeName(title) + "-" + System.currentTimeMillis() + ".jpg"
                )
                bmp.recycle()
                shareFile(f, "image/jpeg", title)
                call("onShareCard", JSONObject().put("phase", "done").put("kind", "image").toString())
            } catch (e: Throwable) {
                call("onShareCard", JSONObject().put("phase", "error").put("err", e.message ?: "image").toString())
            }
            return
        }
        ClipMaker.setFormat(req.optString("vfmt", "story"))
        val song = Library.songs[id]
        if (song == null) {
            call("onShareCard", JSONObject().put("phase", "error").put("err", "noSong").toString())
            return
        }
        val lines = ArrayList<ClipMaker.Line>()
        val arr = req.optJSONArray("lines")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val words = ArrayList<ShareCard.Word>()
                val wa = o.optJSONArray("w")
                if (wa != null) {
                    for (j in 0 until wa.length()) {
                        val wo = wa.optJSONObject(j) ?: continue
                        val wt = wo.optString("x")
                        if (wt.isBlank()) continue
                        words.add(ShareCard.Word(wo.optDouble("t", 0.0).toLong(), wt, wo.optString("tag")))
                    }
                }
                lines.add(ClipMaker.Line(o.optDouble("t", 0.0).toLong(), o.optString("x"), words))
            }
        }
        val out = File(outDir, "VIBE-" + ShareCard.safeName(title) + "-" + System.currentTimeMillis() + ".mp4")
        try {
            ClipMaker.make(
                this,
                song.uri,
                ClipMaker.Request(start, end, title, artist, lines, art, req.optString("style", "card")),
                out,
                onProgress = { p ->
                    call("onShareCard", JSONObject().put("phase", "progress").put("pct", p.toInt()).toString())
                },
                onDone = { ok, err ->
                    if (ok) {
                        val saved = saveClipToDevice(out, out.name)
                        shareFile(out, "video/mp4", title)
                        call(
                            "onShareCard",
                            JSONObject().put("phase", "done").put("kind", "video")
                                .put("info", err.ifBlank { "?" })
                                .put("saved", saved).toString()
                        )
                    } else {
                        call("onShareCard", JSONObject().put("phase", "error").put("err", err).toString())
                    }
                }
            )
        } catch (e: Throwable) {
            call("onShareCard", JSONObject().put("phase", "error").put("err", e.message ?: "video").toString())
        }
    }

    private fun shareFile(f: File, mime: String, title: String) {
        val uri = try {
            ShareCard.uriFor(this, f)
        } catch (_: Throwable) {
            return
        }
        main.post {
            try {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(i, if (title.isBlank()) "VIBE" else title))
            } catch (_: Exception) {
            }
        }
    }

    inner class Bridge {
        // ---- lyrics from the internet (LRCLIB) ----

        @JavascriptInterface
        fun lyricsFetch(id: String?, title: String?, artist: String?, album: String?, durMs: Double) {
            LyricsNet.fetch(
                this@MainActivity, id ?: "", title ?: "", artist ?: "", album ?: "", durMs.toLong()
            ) { res ->
                main.post { call("onLyrics", res.toString()) }
            }
        }

        @JavascriptInterface
        fun lyricsProbe() {
            LyricsNet.probe { txt -> main.post { call("onProbe", JSONObject.quote(txt)) } }
        }

        @JavascriptInterface
        fun lyricsCacheCount(): Int = LyricsNet.cacheSize(this@MainActivity)

        /** Anything the page could not handle lands in a plain text file the user can send us. */
        @JavascriptInterface
        fun logError(msg: String) {
            logLine("JS: " + msg.take(4000))
        }

        @JavascriptInterface
        fun logPath(): String = try {
            logFile().absolutePath
        } catch (_: Throwable) {
            ""
        }

        @JavascriptInterface
        fun lyricsClearCache(): Int = LyricsNet.clearAll(this@MainActivity)

        // ---- share card (image first, then the short video) ----

        @JavascriptInterface
        fun shareCard(json: String) {
            val req = try {
                JSONObject(json)
            } catch (_: Exception) {
                return
            }
            bg { runShareCard(req, false) }
        }

        // ---- VIBE Wrapped ----

        @JavascriptInterface
        fun statsYear(year: Int): String = try {
            Stats.init(this@MainActivity)
            Stats.yearJson(year).toString()
        } catch (e: Throwable) {
            "{\"error\":\"" + (e.message ?: "stats") + "\"}"
        }

        @JavascriptInterface
        fun statsYears(): String = try {
            Stats.init(this@MainActivity)
            org.json.JSONArray(Stats.years()).toString()
        } catch (_: Throwable) {
            "[]"
        }

        /** One recap card as an image, straight into the system share sheet. */
        @JavascriptInterface
        fun shareWrapped(json: String) {
            val req = try {
                JSONObject(json)
            } catch (_: Exception) {
                return
            }
            bg {
                try {
                    Stats.init(this@MainActivity)
                    val art = try {
                        ShareCard.decodeArt(ArtLoader.bytes(this@MainActivity, req.optString("id")), 900)
                    } catch (_: Throwable) {
                        null
                    }
                    val bmp = ShareCard.wrapped(
                        art,
                        req.optString("kicker"),
                        req.optString("big"),
                        req.optString("label"),
                        req.optString("foot"),
                        req.optString("seed", req.optString("kicker"))
                    )
                    val dir = File(cacheDir, "share").apply { if (!exists()) mkdirs() }
                    val f = ShareCard.saveJpeg(bmp, dir, "VIBE-Wrapped-" + System.currentTimeMillis() + ".jpg")
                    bmp.recycle()
                    shareFile(f, "image/jpeg", "VIBE Wrapped")
                    call("onShareCard", JSONObject().put("phase", "done").put("kind", "image").toString())
                } catch (e: Throwable) {
                    call("onShareCard", JSONObject().put("phase", "error").put("err", e.message ?: "wrapped").toString())
                }
            }
        }

        @JavascriptInterface
        fun cancelClip() {
            ClipMaker.cancel()
        }

        @JavascriptInterface
        fun shareClip(json: String) {
            val req = try {
                JSONObject(json)
            } catch (_: Exception) {
                return
            }
            bg { runShareCard(req, true) }
        }

        @JavascriptInterface
        fun deleteSongs(idsJson: String) {
            val ids = ArrayList<String>()
            try {
                val a = JSONArray(idsJson)
                for (i in 0 until a.length()) ids.add(a.getString(i))
            } catch (_: Exception) {
            }
            runOnUiThread { requestDelete(ids) }
        }

        @JavascriptInterface
        fun setCrossfade(seconds: Int) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply { putInt("seconds", seconds) }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_XFADE, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun setAutoMix(on: Boolean, seconds: Int) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply {
                        putBoolean("on", on)
                        putInt("seconds", seconds)
                    }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_AUTOMIX, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                try {
                    val uri = Uri.parse(url)
                    val intent = when (uri.scheme) {
                        "https", "mailto" -> Intent(Intent.ACTION_VIEW, uri)
                        "tel" -> Intent(Intent.ACTION_DIAL, uri)
                        else -> return@runOnUiThread
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }

        /** Live audio analysis for the visualizer: "level,bass,bands...|wave..." (see VibeViz.snapshot). */
        @JavascriptInterface
        fun viz(): String = VibeViz.snapshot()

        @JavascriptInterface
        fun setEq(json: String) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply { putString("json", json) }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_EQ, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun eqInfo(): String = VibeShared.eqInfo

        /** Output devices that can be used for multi-output: [{key,name}]. */
        @JavascriptInterface
        fun multiList(): String = try {
            VibeMulti.listJson(applicationContext)
        } catch (_: Throwable) {
            "[]"
        }

        @JavascriptInterface
        fun multiSet(json: String) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply { putString("json", json) }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_MULTI, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun pickBackground() {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    }
                    startActivityForResult(i, 203)
                } catch (_: Exception) {
                    call("onBackground", "0")
                }
            }
        }

        @JavascriptInterface
        fun pickPlaylistCover(pid: String) {
            runOnUiThread {
                try {
                    pendingCoverPid = pid
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    }
                    startActivityForResult(i, 204)
                } catch (_: Exception) {
                    pendingCoverPid = null
                    call("onPlCover", JSONObject.quote(pid) + ",0")
                }
            }
        }

        @JavascriptInterface
        fun clearPlaylistCover(pid: String) {
            bg { coverFile(pid).delete() }
        }

        @JavascriptInterface
        fun hasBackground(): Boolean = bgFile().exists()

        @JavascriptInterface
        fun clearBackground() {
            bg { bgFile().delete() }
        }

        @JavascriptInterface
        fun nextSong() {
            runOnUiThread {
                withController { c ->
                    if (c.hasNextMediaItem()) {
                        c.seekToNextMediaItem()
                        c.play()
                    }
                }
            }
        }

        @JavascriptInterface
        fun prevSong() {
            runOnUiThread {
                withController { c ->
                    if (c.hasPreviousMediaItem()) c.seekToPreviousMediaItem() else c.seekTo(0L)
                    c.play()
                }
            }
        }

        @JavascriptInterface
        fun setPauseFade(on: Boolean) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply { putBoolean("on", on) }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_PFADE, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun setTheme(color: String, light: Boolean) {
            getSharedPreferences("vibe", MODE_PRIVATE).edit().putString("bg", color).putBoolean("light", light).apply()
            runOnUiThread { paintBars(color, light) }
        }

        @JavascriptInterface
        fun syncRole(): String = "client"

        @JavascriptInterface
        fun syncHasLast(): Boolean =
            getSharedPreferences("vibe", MODE_PRIVATE).getString("syncLast", null) != null

        @JavascriptInterface
        fun syncScan() {
            runOnUiThread { scanSyncCode() }
        }

        @JavascriptInterface
        fun syncConnect(code: String) {
            runOnUiThread { startSync(code) }
        }

        @JavascriptInterface
        fun syncAgain() {
            val last = getSharedPreferences("vibe", MODE_PRIVATE).getString("syncLast", null) ?: return
            runOnUiThread { startSync(last) }
        }

        @JavascriptInterface
        fun shareWifi(json: String) {
            runOnUiThread { startShare(json) }
        }

        @JavascriptInterface
        fun shareStop() {
            shareServer?.stop()
            shareServer = null
        }

        @JavascriptInterface
        fun shareSystem(json: String, title: String) {
            runOnUiThread { doShareSystem(json, title) }
        }

        @JavascriptInterface
        fun syncStop() {
            syncClient?.cancel()
        }

        @JavascriptInterface
        fun setHalal(on: Boolean) {
            val changed = VibeShared.halal != on
            VibeShared.halal = on
            getSharedPreferences("vibe", MODE_PRIVATE).edit().putBoolean("halal", on).apply()
            if (changed) {
                VibeShared.refresh?.invoke()
                VibeWidget.update(applicationContext)
            }
        }

        /** Info guard "on capture": watch for screen recording / casting (Android 15+) and the Volume-down screenshot shortcut. */
        @JavascriptInterface
        fun setCaptureWatch(on: Boolean, vol: Boolean) {
            runOnUiThread {
                watchVol = vol
                if (on != watchCap) {
                    watchCap = on
                    if (on) registerCapture() else unregisterCapture()
                }
            }
        }

        @JavascriptInterface
        fun captureSupport(): Int = Build.VERSION.SDK_INT

        /** "1|60000" = lock on, relock after 60s away. */
        @JavascriptInterface
        fun appLockState(): String = (if (lockOn) "1" else "0") + "|" + lockDelay

        @JavascriptInterface
        fun lockAvailable(): Boolean = deviceLockAvailable()

        /** Favorite ids (JSON array) for the Favorites home-screen widget. */
        @JavascriptInterface
        fun setFavorites(json: String) {
            VibeWidget.saveFavorites(applicationContext, json)
            VibeWidget.update(applicationContext)
        }

        /**
         * The timed lyric lines of the song that is playing, as {"id":..,"lines":[[timeMs,"text"],..]}. The page
         * stays the only lyric parser; the widget picks the line that matches the player position from this.
         */
        /** Per-song play ranges from the page, as {"songId":[startMs,endMs]}. The service enforces them. */
        @JavascriptInterface
        fun setTrims(json: String) {
            try {
                val o = JSONObject(json)
                val map = HashMap<String, LongArray>()
                val it = o.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val a = o.optJSONArray(k) ?: continue
                    if (a.length() < 2) continue
                    map[k] = longArrayOf(a.optLong(0), a.optLong(1))
                }
                VibeShared.trims = map
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun nowLines(json: String) {
            VibeWidget.saveLines(applicationContext, json)
            VibeWidget.update(applicationContext)
        }

        /** Asks for fingerprint / PIN before a locked playlist opens. The answer comes back through VibeUI.onPlAuth(ok). */
        @JavascriptInterface
        fun authPlaylist(title: String) {
            runOnUiThread {
                if (authBusy) return@runOnUiThread
                skipLock = true
                authenticate(title) { ok ->
                    skipLock = false
                    if (lockOn && !locked) hideLock()
                    call("onPlAuth", if (ok) "true" else "false")
                }
            }
        }

        /** Turning the lock on or off asks for the fingerprint / PIN first, so nobody else can change it. */
        @JavascriptInterface
        fun setAppLock(on: Boolean, delayMs: Long, strings: String) {
            runOnUiThread {
                try {
                    val j = JSONObject(strings)
                    getSharedPreferences("vibe", MODE_PRIVATE).edit()
                        .putString("lockT", j.optString("title", ""))
                        .putString("lockH", j.optString("hint", ""))
                        .putString("lockB", j.optString("btn", ""))
                        .putString("lockP", j.optString("prompt", ""))
                        .apply()
                } catch (_: Exception) {
                }
                lockDelay = delayMs.coerceAtLeast(0L)
                getSharedPreferences("vibe", MODE_PRIVATE).edit().putLong("lockDelay", lockDelay).apply()
                applyLockText()
                if (on == lockOn) {
                    call("onAppLock", "$lockOn")
                    return@runOnUiThread
                }
                if (!deviceLockAvailable()) {
                    call("onAppLock", "$lockOn,\"none\"")
                    return@runOnUiThread
                }
                authenticate(lockPrompt()) { ok ->
                    if (ok) {
                        lockOn = on
                        locked = false
                        leftAt = 0L
                        getSharedPreferences("vibe", MODE_PRIVATE).edit().putBoolean("lock", on).apply()
                        hideLock()
                    }
                    call("onAppLock", "$lockOn")
                }
            }
        }

        @JavascriptInterface
        fun setIcon(style: String, theme: String) {
            val alias = "Icon_" + style + "_" + theme
            if (!ICON_NAME.matches(alias)) return
            main.post { pendingIcon = alias }
        }

        @JavascriptInterface
        fun ready() {
            main.post {
                pageReady = true
                lastQueue = ""
                pushInsets()
                pendingOpen?.let {
                    call("onOpenExternal", it)
                    pendingOpen = null
                }
                pendingPlayId?.let {
                    call("onPlayFav", JSONObject.quote(it))
                    pendingPlayId = null
                }
                pushQueue()
                pushState()
            }
        }

        @JavascriptInterface
        fun hasPermission(): Boolean = hasAudio()

        @JavascriptInterface
        fun requestPermission() {
            runOnUiThread { requestAll() }
        }

        @JavascriptInterface
        fun openSettings() {
            runOnUiThread {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
        }

        @JavascriptInterface
        fun getSongs(): String = Library.scan(this@MainActivity).toString()

        @JavascriptInterface
        fun setEdits(json: String) {
            Library.setEdits(json)
        }

        @JavascriptInterface
        fun pickFiles() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "application/ogg"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                startActivityForResult(i, 201)
            }
        }

        @JavascriptInterface
        fun pickLyrics() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivityForResult(i, 202)
            }
        }

        @JavascriptInterface
        fun probeVideo() {
            bg {
                val dir = File(cacheDir, "share").apply { if (!exists()) mkdirs() }
                val out = File(dir, "VIBE-probe.mp4")
                try {
                    if (out.exists()) out.delete()
                } catch (_: Throwable) {
                }
                ClipMaker.probe(this@MainActivity, out) { res ->
                    val saved = if (out.exists()) saveClipToDevice(out, out.name) else ""
                    call(
                        "onProbeVideo",
                        JSONObject().put("res", res).put("saved", saved).toString()
                    )
                }
            }
        }

        @JavascriptInterface
        fun appVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }

        @JavascriptInterface
        fun lyrFolder(): String = if (lyrTree() != null) "yes" else "no"

        @JavascriptInterface
        fun pickLyricsFolder() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                try {
                    startActivityForResult(i, 206)
                } catch (e: Exception) {
                    call("onLyrFolder", JSONObject.quote("fail"))
                }
            }
        }

        @JavascriptInterface
        fun saveLyricsBeside(id: String, text: String) {
            bg {
                val song = Library.songs[id]
                val r = if (song == null) "nosong" else saveSidecar(song, text)
                call("onSidecar", JSONObject.quote(r))
            }
        }

        @JavascriptInterface
        fun lyricsBeside(id: String) {
            bg {
                val song = Library.songs[id]
                val t = if (song == null) "" else readSidecar(song)
                call("onSidecarRead", JSONObject.quote(t))
            }
        }

        @JavascriptInterface
        fun removeExternal(id: String) {
            bg {
                Library.removeExternal(this@MainActivity, id)
                call("onLibraryChanged")
            }
        }

        @JavascriptInterface
        fun playQueue(idsJson: String, startId: String) {
            val items = itemsFor(idsJson)
            if (items.isEmpty()) return
            runOnUiThread {
                withController { c ->
                    val idx = items.indexOfFirst { it.mediaId == startId }.coerceAtLeast(0)
                    c.setMediaItems(items, idx, 0L)
                    c.prepare()
                    c.play()
                }
            }
        }

        @JavascriptInterface
        fun addToQueue(idsJson: String, next: Boolean) {
            val items = itemsFor(idsJson)
            if (items.isEmpty()) return
            runOnUiThread {
                withController { c ->
                    if (c.mediaItemCount == 0) {
                        c.setMediaItems(items)
                        c.prepare()
                        c.play()
                    } else if (next) {
                        c.addMediaItems(c.currentMediaItemIndex + 1, items)
                    } else {
                        c.addMediaItems(items)
                    }
                }
            }
        }

        @JavascriptInterface
        fun removeAt(index: Int) {
            runOnUiThread {
                withController { c ->
                    if (index in 0 until c.mediaItemCount) c.removeMediaItem(index)
                }
            }
        }

        @JavascriptInterface
        fun moveItem(from: Int, to: Int) {
            runOnUiThread {
                withController { c ->
                    val n = c.mediaItemCount
                    if (from in 0 until n && to in 0 until n) c.moveMediaItem(from, to)
                }
            }
        }

        @JavascriptInterface
        fun jumpTo(index: Int) {
            runOnUiThread {
                withController { c ->
                    if (index in 0 until c.mediaItemCount) {
                        c.seekTo(index, 0L)
                        c.play()
                    }
                }
            }
        }

        @JavascriptInterface
        fun clearUpcoming() {
            runOnUiThread {
                withController { c ->
                    val from = c.currentMediaItemIndex + 1
                    if (from < c.mediaItemCount) c.removeMediaItems(from, c.mediaItemCount)
                }
            }
        }

        @JavascriptInterface
        fun toggle() {
            runOnUiThread {
                withController { c ->
                    if (c.playWhenReady && c.playbackState != Player.STATE_ENDED) {
                        c.pause()
                    } else {
                        if (c.playbackState == Player.STATE_IDLE) c.prepare()
                        if (c.playbackState == Player.STATE_ENDED) c.seekTo(0, 0L)
                        c.play()
                    }
                }
            }
        }

        @JavascriptInterface
        fun pause() {
            runOnUiThread { withController { it.pause() } }
        }

        @JavascriptInterface
        fun next() {
            runOnUiThread { withController { if (it.hasNextMediaItem()) it.seekToNextMediaItem() } }
        }

        @JavascriptInterface
        fun previous() {
            runOnUiThread { withController { it.seekToPrevious() } }
        }

        @JavascriptInterface
        fun seekTo(ms: Double) {
            runOnUiThread { withController { it.seekTo(ms.toLong().coerceAtLeast(0L)) } }
        }

        @JavascriptInterface
        fun setSpeed(speed: Double) {
            runOnUiThread { withController { it.setPlaybackSpeed(speed.toFloat().coerceIn(0.25f, 3f)) } }
        }

        @JavascriptInterface
        fun setShuffle(on: Boolean) {
            runOnUiThread { withController { it.shuffleModeEnabled = on } }
        }

        @JavascriptInterface
        fun setRepeat(mode: Int) {
            val m = when (mode) {
                1 -> Player.REPEAT_MODE_ALL
                2 -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            runOnUiThread { withController { it.repeatMode = m } }
        }

        @JavascriptInterface
        fun sleep(minutes: Int, endOfTrack: Boolean) {
            runOnUiThread {
                withController { c ->
                    val args = Bundle().apply {
                        putInt("minutes", minutes)
                        putBoolean("eot", endOfTrack)
                    }
                    c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_SLEEP, Bundle.EMPTY), args)
                }
            }
        }

        @JavascriptInterface
        fun share(id: String) {
            val s = Library.songs[id] ?: return
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = s.mime.ifBlank { "audio/*" }
                    putExtra(Intent.EXTRA_STREAM, s.uri)
                    putExtra(Intent.EXTRA_TITLE, s.title)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, null))
            }
        }

        @JavascriptInterface
        fun makeTone(id: String, startMs: Double, endMs: Double, type: Int, name: String, setDefault: Boolean) {
            runOnUiThread { exportTone(id, startMs.toLong(), endMs.toLong(), type, name, setDefault) }
        }
    }

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val ICON_PREFIX = "com.vibe.music.Icon_"
        private const val ICON_DEFAULT = "com.vibe.music.Icon_glass_aurora"
        private val ICON_NAME = Regex("^Icon_[a-z]+_[a-z]+$")
    }
}
