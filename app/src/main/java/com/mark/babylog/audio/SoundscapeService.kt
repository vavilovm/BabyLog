package com.mark.babylog.audio

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.mark.babylog.MainActivity

/** The service owns playback so closing the screen or locking the phone never stops a loop. */
class SoundscapeService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val preferences = getSharedPreferences("soundscapes", MODE_PRIVATE)
        val lastSound =
            soundscapes.firstOrNull { it.id == preferences.getString("last_sound_id", null) }
                ?: soundscapes.first()
        val player =
            ExoPlayer.Builder(this).build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true,
                )
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_LOCAL)
                repeatMode = Player.REPEAT_MODE_ONE
                setMediaItem(lastSound.mediaItem())
                volume = preferences.getFloat("volume", .25f).coerceIn(0f, 1f)
                addListener(
                    object : Player.Listener {
                        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                            val id = mediaItem?.mediaId ?: return
                            if (
                                reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT &&
                                    soundscapes.any { it.id == id }
                            )
                                preferences.edit().putString("last_sound_id", id).apply()
                        }
                    }
                )
            }
        session =
            MediaSession.Builder(this, player)
                .setSessionActivity(
                    PendingIntent.getActivity(
                        this,
                        0,
                        Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
                .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (session?.player?.playWhenReady != true) stopSelf()
    }

    override fun onDestroy() {
        session?.let {
            it.player.release()
            it.release()
        }
        session = null
        super.onDestroy()
    }
}
