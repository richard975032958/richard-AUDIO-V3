package com.offline.player

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import kotlinx.coroutines.*

class PlayerService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)
    private val prefs by lazy { getSharedPreferences("state", MODE_PRIVATE) }
    private val sleeper = Runnable { player.pause() }
    private val saver = object : Runnable {
        override fun run() { save(); handler.postDelayed(this, 5000) }
    }

    override fun onCreate() {
        super.onCreate()
        val audio = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audio, true)      // pauses for phone calls
            .setHandleAudioBecomingNoisy(true)    // pauses when headphones are removed
            .setWakeMode(C.WAKE_MODE_LOCAL).build()
        runCatching { eq = Equalizer(0, player.audioSessionId); bass = BassBoost(0, player.audioSessionId) }

        // resume last queue and position
        val ids = prefs.getString("ids", "")!!.split(",").mapNotNull { it.toLongOrNull() }
        if (ids.isNotEmpty()) {
            val items = ids.map { MediaItem.Builder().setMediaId("$it").setUri(songUri(it)).build() }
            player.setMediaItems(items, prefs.getInt("index", 0).coerceIn(0, ids.lastIndex), prefs.getLong("pos", 0))
            player.prepare()
        }
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { save(); if (isPlaying) recent() }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { save(); if (player.playWhenReady) recent() }
        })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player).setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>) =
                    Futures.immediateFuture(mediaItems.map { it.buildUpon().setUri(songUri(it.mediaId.toLong())).build() }.toMutableList())
            }).build()
        handler.post(saver)
        instance = this
    }

    private fun recent() {
        val id = player.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        scope.launch { Db.get(this@PlayerService).add(Mark("recent", id)) }
    }

    private fun save() {
        val ids = (0 until player.mediaItemCount).joinToString(",") { player.getMediaItemAt(it).mediaId }
        prefs.edit().putString("ids", ids).putInt("index", player.currentMediaItemIndex).putLong("pos", player.currentPosition).apply()
    }

    fun sleep(minutes: Int) {
        handler.removeCallbacks(sleeper)
        if (minutes > 0) handler.postDelayed(sleeper, minutes * 60_000L)
    }

    val presets get() = listOf("Off") + (eq?.let { e -> (0 until e.numberOfPresets).map { e.getPresetName(it.toShort()) } } ?: emptyList())
    fun preset(i: Int) { eq?.let { it.enabled = i > 0; if (i > 0) it.usePreset((i - 1).toShort()) } }
    fun bassBoost(on: Boolean) { bass?.let { it.setStrength(if (on) 800 else 0); it.enabled = on } }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        save(); handler.removeCallbacksAndMessages(null)
        eq?.release(); bass?.release(); session?.release(); player.release()
        instance = null
        super.onDestroy()
    }

    companion object { var instance: PlayerService? = null }
}
