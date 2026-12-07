package com.moodsonix.app

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebSettings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 1010
        private const val PREFS_NAME = "moodsonix_native_prefs"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_opt_prompt_shown"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Register custom MoodsonixMedia plugin BEFORE BridgeActivity.onCreate() loads plugins
        registerPlugin(MoodsonixMediaPlugin::class.java)
        PlaybackHolder.isActivityAlive = true

        super.onCreate(savedInstanceState)

        configureWebView()
        requestNotificationPermissionIfNeeded()
        showBatteryOptimizationDialogOnce()
        handleIncomingIntent(intent)
    }

    private fun configureWebView() {
        val webView = bridge?.webView ?: return
        webView.settings.apply {
            mediaPlaybackRequiresUserGesture = false
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = true
            allowContentAccess = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        // Enable downloads in WebView on Android
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.isNullOrBlank()) return@setDownloadListener
            try {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    addRequestHeader("User-Agent", userAgent)
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    setTitle(fileName)
                    setDescription("Downloading file...")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
            } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        PlaybackHolder.isActivityAlive = true
        bridge?.webView?.onResume()
        bridge?.webView?.resumeTimers()
    }

    override fun onPause() {
        super.onPause()
        // Keep WebView and JS timers running when backgrounded or screen turns off while music plays
        if (PlaybackHolder.isPlayingOrBuffering()) {
            bridge?.webView?.onResume()
            bridge?.webView?.resumeTimers()
        }
    }

    override fun onStop() {
        super.onStop()
        // Prevent WebView timers/media from suspending after onStop while playing
        if (PlaybackHolder.isPlayingOrBuffering()) {
            bridge?.webView?.onResume()
            bridge?.webView?.resumeTimers()
        }
    }

    override fun onDestroy() {
        PlaybackHolder.isActivityAlive = false
        if (isFinishing && PlaybackHolder.isPlayingOrBuffering() && PlaybackHolder.hasTrack()) {
            val handoffIntent = Intent(this, MoodsonixMediaService::class.java).apply {
                action = MoodsonixMediaService.ACTION_START_HANDOFF
            }
            try {
                ContextCompat.startForegroundService(this, handoffIntent)
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val dataUri = intent?.data ?: return
        val urlStr = dataUri.toString()
        if (urlStr.isBlank()) return

        val webView = bridge?.webView ?: return
        val escapedUrl = urlStr.replace("\\", "\\\\").replace("'", "\\'")

        if (dataUri.scheme == "com.moodsonix.app" && dataUri.host == "auth-callback") {
            webView.postDelayed({
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('moodsonix:authCallback', { detail: '$escapedUrl' }));",
                    null
                )
            }, 350)
        } else if (dataUri.scheme == "https" && dataUri.host == "moodsonix-web2-0.vercel.app") {
            webView.postDelayed({
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('moodsonix:deepLink', { detail: '$escapedUrl' }));",
                    null
                )
            }, 500)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    private fun showBatteryOptimizationDialogOnce() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)) return

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()
            return
        }

        prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()

        AlertDialog.Builder(this)
            .setTitle("Keep Music Playing in Background")
            .setMessage(
                "To prevent Android from pausing Moodsonix when your screen turns off or you switch apps, please set Moodsonix battery usage to Unrestricted."
            )
            .setPositiveButton("Open Settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    try {
                        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                        startActivity(fallback)
                    } catch (_: Exception) {}
                }
            }
            .setNegativeButton("Not Now", null)
            .show()
    }
}
