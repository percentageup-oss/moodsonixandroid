package com.moodsonix.app

import android.os.SystemClock
import java.lang.ref.WeakReference
import kotlin.math.max

data class QueueTrackSnapshot(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnail: String,
    val durationSec: Long,
    val audioUrl: String
)

object PlaybackHolder {
    @Volatile var title: String = ""
    @Volatile var artist: String = ""
    @Volatile var artworkUrl: String = ""
    @Volatile var artworkBytes: ByteArray? = null
    @Volatile var durationMs: Long = 0L
    @Volatile var songId: String = ""
    @Volatile var audioUrl: String = ""

    @Volatile var playbackState: String = "none" // "playing" | "paused" | "buffering" | "none"
    @Volatile var positionMs: Long = 0L
    @Volatile var positionUpdatedAtElapsedMs: Long = 0L

    @Volatile var isActivityAlive: Boolean = false
    @Volatile var backgroundHandoffActive: Boolean = false
    @Volatile var currentQueueIndex: Int = -1
    @Volatile var repeatMode: String = "off"
    @Volatile var isShuffled: Boolean = false
    @Volatile var queueTracks: List<QueueTrackSnapshot> = emptyList()

    var pluginRef: WeakReference<MoodsonixMediaPlugin>? = null
    var serviceRef: WeakReference<MoodsonixMediaService>? = null

    fun hasTrack(): Boolean {
        return title.isNotBlank() || songId.isNotBlank()
    }

    fun isPlayingOrBuffering(): Boolean {
        return playbackState == "playing" || playbackState == "buffering"
    }

    fun updatePosition(newPosMs: Long) {
        positionMs = max(0L, newPosMs)
        positionUpdatedAtElapsedMs = SystemClock.elapsedRealtime()
    }

    fun currentExtrapolatedPositionMs(): Long {
        val base = positionMs
        if (playbackState != "playing" || positionUpdatedAtElapsedMs <= 0L) {
            return base
        }
        val delta = max(0L, SystemClock.elapsedRealtime() - positionUpdatedAtElapsedMs)
        val estimated = base + delta
        return if (durationMs > 0L) estimated.coerceIn(0L, durationMs) else estimated
    }

    fun emitMediaAction(action: String, seekTimeSec: Double? = null) {
        val plugin = pluginRef?.get()
        if (isActivityAlive && plugin != null) {
            plugin.emitMediaAction(action, seekTimeSec)
            return
        }
        val service = serviceRef?.get()
        if (backgroundHandoffActive && service != null) {
            service.handleBackgroundMediaAction(action, seekTimeSec)
        }
    }
}
