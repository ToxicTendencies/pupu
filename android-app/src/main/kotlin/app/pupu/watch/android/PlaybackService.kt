package app.pupu.watch.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Foreground service for §95: the connection, playback, audio and the room must survive
 * minimising the app, switching to another app and turning the screen off.
 *
 * It owns the [MediaSession] (system media buttons + the media notification with play/pause/stop)
 * and holds the wake lock and the Wi-Fi lock for as long as the player is actually playing, so
 * the CPU is not suspended and the network is not dropped with the screen off.
 *
 * The ExoPlayer itself lives in [NativePlayer] (process scope): both this service and the
 * activity drive the same instance, so a dead activity never stops background playback.
 */
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val playingListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) acquireLocks() else releaseLocks()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = NativePlayer.get(this)
        player.addListener(playingListener)
        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        mediaSession?.player?.removeListener(playingListener)
        releaseLocks()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    /** §95 («экран выкл.»): keep the CPU awake and the Wi-Fi link up while the video plays. */
    private fun acquireLocks() {
        if (wakeLock == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pupu-watch:playback").apply {
                setReferenceCounted(false)
            }
        }
        wakeLock?.takeIf { !it.isHeld }?.acquire()
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pupu-watch:playback")
            lock.setReferenceCounted(false)
            wifiLock = lock
        }
        wifiLock?.takeIf { !it.isHeld }?.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
    }

    companion object {
        /**
         * Brings the foreground service up while a source is on air. Starting it again is a
         * no-op for the user: media3 re-uses the same notification and service instance.
         */
        fun ensureStarted(context: Context) {
            context.startForegroundService(Intent(context, PlaybackService::class.java))
        }

        /** Ends background playback; the notification disappears with the service. */
        fun stop(context: Context) {
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }
}
