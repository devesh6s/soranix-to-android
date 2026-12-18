package com.soranix.app

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media.MediaBrowserServiceCompat
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * MediaBrowserServiceCompat for Android Auto.
 *
 * Makes Soranix appear in the car's media list with:
 * - A browse tree (YouTube Music: home, liked, playlists)
 * - A MediaSession for playback controls (play/pause/next/prev/seek)
 * - Now-playing metadata (title, artist, album)
 */
class MediaService : MediaBrowserServiceCompat() {

    companion object {
        private const val TAG = "MediaService"
        private const val ROOT_ID = "__root__"
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "soranix-media"
        const val ID_HOME = "ytm_home"
        const val ID_LIKED = "ytm_liked"
        const val ID_HISTORY = "ytm_history"
        const val ID_PLAYLISTS = "ytm_playlists"
    }

    private var mediaSession: MediaSessionCompat? = null
    private var ytmManager: YtmManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    data class MediaItem(
        val id: String,
        val title: String,
        val artist: String = "",
        val album: String = "",
        val durationMs: Long = 0,
        val artUrl: String = "",
        val isPlayable: Boolean = true,
        val isBrowsable: Boolean = false
    )

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "MediaService created")
        scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

        mediaSession = MediaSessionCompat(this, "Soranix").apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            isActive = true
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { sendCommand("play") }
                override fun onPause() { sendCommand("pause") }
                override fun onSkipToNext() { sendCommand("next") }
                override fun onSkipToPrevious() { sendCommand("prev") }
                override fun onSeekTo(pos: Long) { sendCommand("seek", pos) }
                override fun onStop() { sendCommand("pause") }
            })
            setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP
                    )
                    .setState(PlaybackStateCompat.STATE_NONE, 0, 1f)
                    .build()
            )
        }
        sessionToken = mediaSession?.sessionToken

        // Keep audio alive when the app is in the background: foreground service + audio focus
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        requestAudioFocus()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "MediaService destroyed")
        abandonAudioFocus()
        mediaSession?.release()
        mediaSession = null
        scope?.cancel()
        ytmManager = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Soranix")
            .setContentText("YouTube Music")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun requestAudioFocus() {
        val am = getSystemService(AudioManager::class.java) ?: return
        audioManager = am
        @Suppress("DEPRECATION")
        am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        @Suppress("DEPRECATION")
        am.abandonAudioFocus(null)
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        Log.d(TAG, "onGetRoot from $clientPackageName")
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<android.support.v4.media.MediaBrowserCompat.MediaItem>>
    ) {
        Log.d(TAG, "onLoadChildren: $parentId")
        scope?.launch {
            val items = when (parentId) {
                ROOT_ID -> listOf(
                    MediaItem(ID_HOME, "Home", isBrowsable = true),
                    MediaItem(ID_LIKED, "Liked Songs", isBrowsable = true),
                    MediaItem(ID_HISTORY, "History", isBrowsable = true),
                    MediaItem(ID_PLAYLISTS, "Your Playlists", isBrowsable = true)
                )
                ID_HOME -> emptyList()  // TODO: populate from YTM
                ID_LIKED -> emptyList()
                ID_HISTORY -> emptyList()
                ID_PLAYLISTS -> emptyList()
                else -> emptyList()
            }

            val mediaItems = items.map { item ->
                val desc = MediaDescriptionCompat.Builder()
                    .setMediaId(item.id)
                    .setTitle(item.title)
                    .setSubtitle(item.artist)
                    .setDescription(item.album)
                    .build()
                android.support.v4.media.MediaBrowserCompat.MediaItem(
                    desc,
                    if (item.isBrowsable)
                        android.support.v4.media.MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    else
                        android.support.v4.media.MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                )
            }.toMutableList()

            result.sendResult(mediaItems)
        }
    }

    private fun sendCommand(fn: String, arg: Any? = null) {
        val manager = ytmManager ?: return
        val argsJson = if (arg != null) "[${arg}]" else "[]"
        manager.execute(fn, argsJson, "media_cmd_${System.nanoTime()}")
    }

    fun updatePlaybackState(state: JSONObject) {
        val session = mediaSession ?: return
        handler.post {
            try {
                val isPlaying = state.optInt("ps", 0) == 1
                val position = state.optLong("pos", 0)
                val duration = state.optLong("dur", 0)
                val title = state.optString("title", "")
                val artist = state.optString("artist", "")
                val album = state.optString("album", "")

                session.setMetadata(
                    MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
                        .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
                        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration)
                        .build()
                )

                session.setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setActions(
                            PlaybackStateCompat.ACTION_PLAY or
                            PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackStateCompat.ACTION_SEEK_TO or
                            PlaybackStateCompat.ACTION_STOP
                        )
                        .setState(
                            if (isPlaying) PlaybackStateCompat.STATE_PLAYING
                            else PlaybackStateCompat.STATE_PAUSED,
                            position, 1f
                        )
                        .build()
                )
                Log.d(TAG, "Updated: $title - $artist (playing=$isPlaying)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update playback state", e)
            }
        }
    }

    fun setYtmManager(manager: YtmManager) {
        this.ytmManager = manager
    }
}