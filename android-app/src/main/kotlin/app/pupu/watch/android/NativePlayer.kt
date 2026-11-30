package app.pupu.watch.android

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Process-wide native player (§95): playback must outlive MainActivity — rotation, a minimised
 * window or a background activity kill must not stop the video or its audio. The activity
 * attaches its PlayerView to this instance and [PlaybackService] keeps it running through the
 * foreground service.
 *
 * The instance is never released while the process lives: an idle player without media items
 * holds no decoder, and releasing it would make [androidx.media3.session.MediaSession] throw
 * when it detaches its listener from the released player.
 */
object NativePlayer {

    /** Installed by the activity while its UI is alive; cleared in its onDestroy. */
    @Volatile
    var onError: ((PlaybackException) -> Unit)? = null

    @Volatile
    private var player: ExoPlayer? = null

    @Synchronized
    fun get(context: Context): ExoPlayer {
        player?.let { return it }
        val built = ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            // Headphones pulled out / another app takes audio → pause instead of blasting on.
            .setHandleAudioBecomingNoisy(true)
            .build()
        built.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                onError?.invoke(error)
            }
        })
        player = built
        return built
    }
}
