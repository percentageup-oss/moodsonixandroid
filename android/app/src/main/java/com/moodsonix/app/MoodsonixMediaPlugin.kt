package com.moodsonix.app

import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import java.lang.ref.WeakReference
import kotlin.math.roundToLong

@CapacitorPlugin(name = "MoodsonixMedia")
class MoodsonixMediaPlugin : Plugin() {

    override fun load() {
        super.load()
        PlaybackHolder.pluginRef = WeakReference(this)
    }

    override fun handleOnDestroy() {
        if (PlaybackHolder.pluginRef?.get() === this) {
            PlaybackHolder.pluginRef = null
        }
        super.handleOnDestroy()
    }

    @PluginMethod
    fun setMetadata(call: PluginCall) {
        val title = call.getString("title") ?: ""
        val artist = call.getString("artist") ?: ""
        val artworkUrl = call.getString("artworkUrl") ?: ""
        val durationMs = (call.getDouble("durationMs") ?: 0.0).roundToLong().coerceAtLeast(0L)
        val songId = call.getString("songId") ?: ""
        val audioUrl = call.getString("audioUrl") ?: ""

        val artworkChanged = artworkUrl != PlaybackHolder.artworkUrl
        PlaybackHolder.title = title
        PlaybackHolder.artist = artist
        PlaybackHolder.artworkUrl = artworkUrl
        PlaybackHolder.durationMs = durationMs
        PlaybackHolder.songId = songId
        PlaybackHolder.audioUrl = audioUrl
        if (artworkChanged) {
            PlaybackHolder.artworkBytes = null
        }

        if (PlaybackHolder.hasTrack()) {
            dispatchServiceAction(MoodsonixMediaService.ACTION_UPDATE_METADATA, requireForeground = PlaybackHolder.isPlayingOrBuffering())
        } else {
            PlaybackHolder.serviceRef?.get()?.refreshSessionState()
        }
        call.resolve()
    }

    @PluginMethod
    fun setPlaybackState(call: PluginCall) {
        val state = call.getString("state") ?: "paused"
        val positionMs = (call.getDouble("positionMs") ?: 0.0).roundToLong().coerceAtLeast(0L)

        val wasPlaying = PlaybackHolder.isPlayingOrBuffering()
        PlaybackHolder.playbackState = state
        PlaybackHolder.updatePosition(positionMs)

        if (state == "none") {
            dispatchServiceAction(MoodsonixMediaService.ACTION_STOP_SERVICE, requireForeground = false)
        } else if (PlaybackHolder.hasTrack()) {
            val needFg = state == "playing" || state == "buffering" || (!wasPlaying && PlaybackHolder.serviceRef?.get() == null)
            dispatchServiceAction(MoodsonixMediaService.ACTION_UPDATE_STATE, requireForeground = needFg)
        }
        call.resolve()
    }

    @PluginMethod
    fun syncQueue(call: PluginCall) {
        val rawTracks: JSArray? = call.getArray("tracks")
        val list = mutableListOf<QueueTrackSnapshot>()
        if (rawTracks != null) {
            for (i in 0 until rawTracks.length()) {
                val obj = rawTracks.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                if (id.isBlank()) continue
                list.add(
                    QueueTrackSnapshot(
                        id = id,
                        title = obj.optString("title", "Unknown Title"),
                        artist = obj.optString("artist", "Unknown Artist"),
                        thumbnail = obj.optString("thumbnail", ""),
                        durationSec = obj.optLong("duration", 0L),
                        audioUrl = obj.optString("audioUrl", "")
                    )
                )
            }
        }
        PlaybackHolder.queueTracks = list
        PlaybackHolder.currentQueueIndex = -1
        PlaybackHolder.repeatMode = call.getString("repeatMode") ?: "off"
        PlaybackHolder.isShuffled = call.getBoolean("isShuffled") ?: false
        call.resolve()
    }

    @PluginMethod
    fun openExternalAuth(call: PluginCall) {
        val url = call.getString("url")
        if (url.isNullOrBlank()) {
            call.reject("Missing auth url")
            return
        }
        val act = activity ?: run {
            call.reject("Activity unavailable")
            return
        }
        act.runOnUiThread {
            try {
                val customTabs = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                customTabs.launchUrl(act, Uri.parse(url))
                call.resolve()
            } catch (_: Exception) {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    act.startActivity(intent)
                    call.resolve()
                } catch (err: Exception) {
                    call.reject("Failed to open auth browser", err)
                }
            }
        }
    }

    @PluginMethod
    fun takeBackgroundHandoff(call: PluginCall) {
        val result = JSObject()
        if (PlaybackHolder.backgroundHandoffActive) {
            result.put("active", true)
            result.put("songId", PlaybackHolder.songId)
            result.put("positionMs", PlaybackHolder.currentExtrapolatedPositionMs())
            result.put("isPlaying", PlaybackHolder.isPlayingOrBuffering())
            PlaybackHolder.backgroundHandoffActive = false
            PlaybackHolder.serviceRef?.get()?.stopBackgroundHandoff()
        } else {
            result.put("active", false)
        }
        call.resolve(result)
    }

    fun emitMediaAction(action: String, seekTimeSec: Double? = null) {
        val payload = JSObject().put("action", action)
        if (seekTimeSec != null) {
            payload.put("seekTime", seekTimeSec)
        }
        notifyListeners("mediaAction", payload)
    }

    private fun dispatchServiceAction(action: String, requireForeground: Boolean) {
        val ctx = context ?: return
        val service = PlaybackHolder.serviceRef?.get()
        if (service != null) {
            service.handleDirectCommand(action)
            return
        }
        val intent = Intent(ctx, MoodsonixMediaService::class.java).apply {
            this.action = action
        }
        try {
            if (requireForeground) {
                ContextCompat.startForegroundService(ctx, intent)
            } else if (action != MoodsonixMediaService.ACTION_STOP_SERVICE) {
                ctx.startService(intent)
            }
        } catch (_: Exception) {
            try {
                ContextCompat.startForegroundService(ctx, intent)
            } catch (_: Exception) {}
        }
    }
}
