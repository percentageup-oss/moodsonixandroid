package com.moodsonix.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToLong
import kotlin.random.Random

@OptIn(UnstableApi::class)
class MoodsonixMediaService : MediaSessionService() {

    companion object {
        const val CHANNEL_ID = "moodsonix_playback_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_UPDATE_METADATA = "com.moodsonix.app.ACTION_UPDATE_METADATA"
        const val ACTION_UPDATE_STATE = "com.moodsonix.app.ACTION_UPDATE_STATE"
        const val ACTION_STOP_SERVICE = "com.moodsonix.app.ACTION_STOP_SERVICE"
        const val ACTION_START_HANDOFF = "com.moodsonix.app.ACTION_START_HANDOFF"
        private const val PUBLIC_ORIGIN = "https://moodsonix-web2-0.vercel.app"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var artworkJob: Job? = null
    private var lastFetchedArtworkUrl: String = ""

    private lateinit var mirrorPlayer: MirroredWebPlayer
    private var mediaSession: MediaSession? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var audioManager: AudioManager? = null
    private var modeListener: Any? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var noisyReceiverRegistered = false

    private var handoffWebView: WebView? = null
    private var handoffReady = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (PlaybackHolder.isPlayingOrBuffering()) {
                    PlaybackHolder.emitMediaAction("pause")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        PlaybackHolder.serviceRef = WeakReference(this)
        createNotificationChannel()

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID)
            .setChannelName(R.string.app_name)
            .build()
            .apply {
                setSmallIcon(R.drawable.ic_stat_moodsonix)
            }
        setMediaNotificationProvider(notificationProvider)

        mirrorPlayer = MirroredWebPlayer(Looper.getMainLooper())

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, mirrorPlayer)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()

        registerAudioMonitoring()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP_SERVICE && !PlaybackHolder.backgroundHandoffActive) {
            releaseLocks()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (PlaybackHolder.isPlayingOrBuffering() || action == ACTION_START_HANDOFF) {
            ensureForegroundStarted()
        }

        if (action != null) {
            handleDirectCommand(action)
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep music playing when user swipes Moodsonix from Recent Apps
        if (PlaybackHolder.isPlayingOrBuffering() && PlaybackHolder.hasTrack()) {
            ensureForegroundStarted()
            if (!PlaybackHolder.isActivityAlive && handoffWebView == null) {
                startBackgroundHandoff()
            }
            return
        }
        stopBackgroundHandoff()
        releaseLocks()
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        unregisterAudioMonitoring()
        stopBackgroundHandoff()
        releaseLocks()
        artworkJob?.cancel()
        serviceScope.cancel()
        mediaSession?.release()
        mediaSession = null
        if (PlaybackHolder.serviceRef?.get() === this) {
            PlaybackHolder.serviceRef = null
        }
        super.onDestroy()
    }

    fun handleDirectCommand(action: String) {
        mainHandler.post {
            when (action) {
                ACTION_UPDATE_METADATA -> {
                    fetchArtworkIfNeeded(PlaybackHolder.artworkUrl)
                    refreshSessionState()
                }
                ACTION_UPDATE_STATE -> {
                    updateLocksForPlaybackState()
                    if (PlaybackHolder.isPlayingOrBuffering()) {
                        ensureForegroundStarted()
                    }
                    refreshSessionState()
                }
                ACTION_START_HANDOFF -> {
                    if (PlaybackHolder.isPlayingOrBuffering() && PlaybackHolder.hasTrack()) {
                        ensureForegroundStarted()
                        updateLocksForPlaybackState()
                        startBackgroundHandoff()
                    }
                }
                ACTION_STOP_SERVICE -> {
                    stopBackgroundHandoff()
                    releaseLocks()
                    refreshSessionState()
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
    }

    fun refreshSessionState() {
        mainHandler.post {
            if (::mirrorPlayer.isInitialized) {
                mirrorPlayer.notifyStateChanged()
            }
        }
    }

    private fun ensureForegroundStarted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notification = buildFallbackNotification()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (_: Exception) {}
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun buildFallbackNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_moodsonix)
            .setContentTitle(PlaybackHolder.title.ifBlank { "Moodsonix" })
            .setContentText(PlaybackHolder.artist.ifBlank { "Playing music in background" })
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Moodsonix Playback",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Media playback controls and lock screen notification"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun updateLocksForPlaybackState() {
        if (PlaybackHolder.isPlayingOrBuffering()) {
            acquireLocks()
        } else {
            releaseLocks()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Moodsonix::PlaybackWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {}

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "Moodsonix::PlaybackWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {}
    }

    private fun registerAudioMonitoring() {
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        // Pause when wired/Bluetooth headphones unplug (AUDIO_BECOMING_NOISY)
        if (!noisyReceiverRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(becomingNoisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(becomingNoisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        }

        // Pause on incoming call / ringtone / active call (Android 12+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                if (mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL) {
                    if (PlaybackHolder.isPlayingOrBuffering()) {
                        PlaybackHolder.emitMediaAction("pause")
                    }
                }
            }
            modeListener = listener
            try {
                audioManager?.addOnModeChangedListener(mainExecutor, listener)
            } catch (_: Exception) {}
        }

        // Extra Bluetooth/wired headphone disconnect detection
        val devCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val hadHeadset = removedDevices?.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } == true
                if (hadHeadset && PlaybackHolder.isPlayingOrBuffering()) {
                    PlaybackHolder.emitMediaAction("pause")
                }
            }
        }
        audioDeviceCallback = devCallback
        try {
            audioManager?.registerAudioDeviceCallback(devCallback, mainHandler)
        } catch (_: Exception) {}
    }

    private fun unregisterAudioMonitoring() {
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(becomingNoisyReceiver)
            } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeListener != null) {
            try {
                audioManager?.removeOnModeChangedListener(modeListener as AudioManager.OnModeChangedListener)
            } catch (_: Exception) {}
            modeListener = null
        }
        if (audioDeviceCallback != null) {
            try {
                audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {}
            audioDeviceCallback = null
        }
    }

    private fun fetchArtworkIfNeeded(url: String) {
        if (url.isBlank() || (url == lastFetchedArtworkUrl && PlaybackHolder.artworkBytes != null)) {
            return
        }
        lastFetchedArtworkUrl = url
        artworkJob?.cancel()
        artworkJob = serviceScope.launch {
            val bytes = withContext(Dispatchers.IO) { downloadArtworkBytes(url) }
            if (url == PlaybackHolder.artworkUrl && bytes != null) {
                PlaybackHolder.artworkBytes = bytes
                refreshSessionState()
            }
        }
    }

    private fun downloadArtworkBytes(urlStr: String): ByteArray? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
            }
            conn.inputStream.use { input ->
                val bmp = BitmapFactory.decodeStream(input) ?: return null
                val maxDim = 512
                val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
                    val ratio = minOf(maxDim.toFloat() / bmp.width, maxDim.toFloat() / bmp.height)
                    Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * ratio).toInt().coerceAtLeast(1),
                        (bmp.height * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    bmp
                }
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    // Headless WebView continuation if user swipes Moodsonix away from recent apps while playing
    @SuppressLint("SetJavaScriptEnabled")
    fun startBackgroundHandoff() {
        mainHandler.post {
            if (handoffWebView != null || !PlaybackHolder.hasTrack()) return@post
            PlaybackHolder.backgroundHandoffActive = true

            val wv = WebView(applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        handoffReady = true
                        val startSec = PlaybackHolder.currentExtrapolatedPositionMs() / 1000.0
                        loadHandoffTrack(PlaybackHolder.songId, PlaybackHolder.audioUrl, startSec)
                    }
                }
                addJavascriptInterface(HandoffJsBridge(), "MoodsonixBg")
            }
            handoffWebView = wv
            handoffReady = false

            val html = """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8" />
                  <script src="https://www.youtube.com/iframe_api"></script>
                </head>
                <body>
                  <div id="yt"></div>
                  <audio id="aud" preload="auto"></audio>
                  <script>
                    var ytPlayer = null;
                    var ytReady = false;
                    var pending = null;
                    var audioEl = document.getElementById('aud');
                    var isDirect = false;
                    var posTimer = null;

                    function startPoll() {
                      if (posTimer) clearInterval(posTimer);
                      posTimer = setInterval(function() {
                        try {
                          if (isDirect && !audioEl.paused) {
                            MoodsonixBg.onProgress(Math.floor((audioEl.currentTime || 0) * 1000), Math.floor((audioEl.duration || 0) * 1000));
                          } else if (!isDirect && ytReady && ytPlayer && ytPlayer.getPlayerState && ytPlayer.getPlayerState() === 1) {
                            MoodsonixBg.onProgress(Math.floor((ytPlayer.getCurrentTime() || 0) * 1000), Math.floor((ytPlayer.getDuration() || 0) * 1000));
                          }
                        } catch (e) {}
                      }, 1000);
                    }

                    audioEl.addEventListener('playing', function() { MoodsonixBg.onState('playing'); startPoll(); });
                    audioEl.addEventListener('pause', function() { if (!audioEl.ended) MoodsonixBg.onState('paused'); });
                    audioEl.addEventListener('waiting', function() { MoodsonixBg.onState('buffering'); });
                    audioEl.addEventListener('ended', function() { MoodsonixBg.onEnded(); });

                    window.onYouTubeIframeAPIReady = function() {
                      ytPlayer = new YT.Player('yt', {
                        height: '200',
                        width: '200',
                        playerVars: {
                          autoplay: 1,
                          controls: 0,
                          enablejsapi: 1,
                          playsinline: 1,
                          origin: '$PUBLIC_ORIGIN',
                          widget_referrer: '$PUBLIC_ORIGIN'
                        },
                        events: {
                          onReady: function() {
                            ytReady = true;
                            if (pending && !pending.audioUrl) {
                              ytPlayer.loadVideoById({ videoId: pending.songId, startSeconds: pending.startSec });
                              ytPlayer.playVideo();
                              pending = null;
                            }
                          },
                          onStateChange: function(e) {
                            if (isDirect) return;
                            if (e.data === 1) { MoodsonixBg.onState('playing'); startPoll(); }
                            else if (e.data === 2) MoodsonixBg.onState('paused');
                            else if (e.data === 3) MoodsonixBg.onState('buffering');
                            else if (e.data === 0) MoodsonixBg.onEnded();
                          },
                          onError: function() { MoodsonixBg.onEnded(); }
                        }
                      });
                    };

                    window.mxLoadTrack = function(songId, audioUrl, startSec) {
                      if (audioUrl) {
                        isDirect = true;
                        if (ytReady && ytPlayer) try { ytPlayer.pauseVideo(); } catch (e) {}
                        audioEl.src = audioUrl;
                        audioEl.currentTime = startSec || 0;
                        audioEl.play().catch(function(){});
                      } else {
                        isDirect = false;
                        audioEl.pause();
                        if (ytReady && ytPlayer) {
                          ytPlayer.loadVideoById({ videoId: songId, startSeconds: startSec || 0 });
                          ytPlayer.playVideo();
                        } else {
                          pending = { songId: songId, audioUrl: '', startSec: startSec || 0 };
                        }
                      }
                    };
                    window.mxPlay = function() {
                      if (isDirect) audioEl.play().catch(function(){});
                      else if (ytReady && ytPlayer) ytPlayer.playVideo();
                    };
                    window.mxPause = function() {
                      if (isDirect) audioEl.pause();
                      else if (ytReady && ytPlayer) ytPlayer.pauseVideo();
                    };
                    window.mxSeek = function(sec) {
                      if (isDirect) audioEl.currentTime = sec;
                      else if (ytReady && ytPlayer) ytPlayer.seekTo(sec, true);
                    };
                  </script>
                </body>
                </html>
            """.trimIndent()

            wv.loadDataWithBaseURL(PUBLIC_ORIGIN, html, "text/html", "UTF-8", null)
        }
    }

    private fun loadHandoffTrack(songId: String, audioUrl: String, startSec: Double) {
        val safeSongId = songId.replace("'", "")
        val safeAudio = audioUrl.replace("'", "")
        handoffWebView?.evaluateJavascript(
            "window.mxLoadTrack && window.mxLoadTrack('$safeSongId', '$safeAudio', $startSec);",
            null
        )
    }

    fun stopBackgroundHandoff() {
        mainHandler.post {
            PlaybackHolder.backgroundHandoffActive = false
            handoffReady = false
            handoffWebView?.let { wv ->
                try {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                } catch (_: Exception) {}
            }
            handoffWebView = null
        }
    }

    fun handleBackgroundMediaAction(action: String, seekTimeSec: Double? = null) {
        mainHandler.post {
            when (action) {
                "play" -> {
                    PlaybackHolder.playbackState = "playing"
                    updateLocksForPlaybackState()
                    handoffWebView?.evaluateJavascript("window.mxPlay && window.mxPlay();", null)
                    refreshSessionState()
                }
                "pause" -> {
                    PlaybackHolder.playbackState = "paused"
                    updateLocksForPlaybackState()
                    handoffWebView?.evaluateJavascript("window.mxPause && window.mxPause();", null)
                    refreshSessionState()
                }
                "seekTo" -> {
                    val sec = (seekTimeSec ?: 0.0).coerceAtLeast(0.0)
                    PlaybackHolder.updatePosition((sec * 1000.0).roundToLong())
                    handoffWebView?.evaluateJavascript("window.mxSeek && window.mxSeek($sec);", null)
                    refreshSessionState()
                }
                "next" -> advanceBackgroundTrack()
                "previous" -> {
                    if (PlaybackHolder.currentExtrapolatedPositionMs() > 4000L) {
                        handleBackgroundMediaAction("seekTo", 0.0)
                    } else {
                        handleBackgroundMediaAction("seekTo", 0.0)
                    }
                }
            }
        }
    }

    private fun advanceBackgroundTrack() {
        if (PlaybackHolder.repeatMode == "one" && PlaybackHolder.hasTrack()) {
            handleBackgroundMediaAction("seekTo", 0.0)
            handleBackgroundMediaAction("play")
            return
        }
        val queue = PlaybackHolder.queueTracks
        val nextIndex = if (PlaybackHolder.isShuffled && queue.size > 1) {
            Random.nextInt(queue.size)
        } else {
            PlaybackHolder.currentQueueIndex + 1
        }
        if (nextIndex in queue.indices) {
            PlaybackHolder.currentQueueIndex = nextIndex
            val next = queue[nextIndex]
            PlaybackHolder.songId = next.id
            PlaybackHolder.title = next.title
            PlaybackHolder.artist = next.artist
            PlaybackHolder.artworkUrl = next.thumbnail
            PlaybackHolder.artworkBytes = null
            PlaybackHolder.durationMs = next.durationSec * 1000L
            PlaybackHolder.audioUrl = next.audioUrl
            PlaybackHolder.updatePosition(0L)
            PlaybackHolder.playbackState = "playing"
            fetchArtworkIfNeeded(next.thumbnail)
            loadHandoffTrack(next.id, next.audioUrl, 0.0)
            refreshSessionState()
        } else {
            handleBackgroundMediaAction("pause")
        }
    }

    private inner class HandoffJsBridge {
        @JavascriptInterface
        fun onState(state: String) {
            mainHandler.post {
                PlaybackHolder.playbackState = state
                updateLocksForPlaybackState()
                refreshSessionState()
            }
        }

        @JavascriptInterface
        fun onProgress(posMs: Long, durMs: Long) {
            mainHandler.post {
                PlaybackHolder.updatePosition(posMs)
                if (durMs > 0L) {
                    PlaybackHolder.durationMs = durMs
                }
            }
        }

        @JavascriptInterface
        fun onEnded() {
            mainHandler.post { advanceBackgroundTrack() }
        }
    }

    private inner class MirroredWebPlayer(looper: Looper) : SimpleBasePlayer(looper) {

        fun notifyStateChanged() {
            invalidateState()
        }

        override fun getState(): State {
            val hasTrack = PlaybackHolder.hasTrack()
            val commands = Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_PREPARE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_METADATA,
                    Player.COMMAND_GET_TIMELINE
                )
                .build()

            val playerState = when (PlaybackHolder.playbackState) {
                "playing", "paused" -> if (hasTrack) Player.STATE_READY else Player.STATE_IDLE
                "buffering" -> Player.STATE_BUFFERING
                else -> Player.STATE_IDLE
            }

            val builder = State.Builder()
                .setAvailableCommands(commands)
                .setPlayWhenReady(
                    PlaybackHolder.isPlayingOrBuffering(),
                    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
                )
                .setPlaybackState(playerState)
                .setContentPositionMs(PositionSupplier { PlaybackHolder.currentExtrapolatedPositionMs() })

            if (hasTrack) {
                val metaBuilder = MediaMetadata.Builder()
                    .setTitle(PlaybackHolder.title.ifBlank { "Moodsonix" })
                    .setArtist(PlaybackHolder.artist.ifBlank { "Moodsonix" })
                    .setAlbumTitle("Moodsonix")
                    .setDisplayTitle(PlaybackHolder.title.ifBlank { "Moodsonix" })
                    .setSubtitle(PlaybackHolder.artist.ifBlank { "Moodsonix" })

                PlaybackHolder.artworkBytes?.let { bytes ->
                    metaBuilder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
                if (PlaybackHolder.artworkUrl.isNotBlank()) {
                    metaBuilder.setArtworkUri(Uri.parse(PlaybackHolder.artworkUrl))
                }

                val metadata = metaBuilder.build()
                val mediaId = PlaybackHolder.songId.ifBlank { "moodsonix-track" }
                val mediaItem = MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setMediaMetadata(metadata)
                    .build()

                val durationUs = if (PlaybackHolder.durationMs > 0L) {
                    PlaybackHolder.durationMs * 1000L
                } else {
                    C.TIME_UNSET
                }

                val itemData = MediaItemData.Builder(mediaId)
                    .setMediaItem(mediaItem)
                    .setMediaMetadata(metadata)
                    .setDurationUs(durationUs)
                    .setIsSeekable(PlaybackHolder.durationMs > 0L)
                    .build()

                builder
                    .setPlaylist(listOf(itemData))
                    .setCurrentMediaItemIndex(0)
            } else {
                builder
                    .setPlaylist(emptyList())
                    .setCurrentMediaItemIndex(C.INDEX_UNSET)
            }

            return builder.build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            PlaybackHolder.emitMediaAction(if (playWhenReady) "play" else "pause")
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(
            mediaItemIndex: Int,
            positionMs: Long,
            seekCommand: @Player.Command Int
        ): ListenableFuture<*> {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                    PlaybackHolder.emitMediaAction("next")
                }
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                    PlaybackHolder.emitMediaAction("previous")
                }
                else -> {
                    val safeMs = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
                    PlaybackHolder.emitMediaAction("seekTo", safeMs / 1000.0)
                }
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            PlaybackHolder.emitMediaAction("pause")
            return Futures.immediateVoidFuture()
        }
    }
}
