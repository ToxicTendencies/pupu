package app.pupu.watch.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import app.pupu.watch.client.RoomClientController
import app.pupu.watch.core.playback.AudioMixer
import app.pupu.watch.core.playback.AudioStreamSpec
import java.io.ByteArrayOutputStream

/**
 * §123 screen share on Android (plan slice 3): MediaProjection → VirtualDisplay → ImageReader
 * → JPEG → `screenFrameReady`, inside a foreground service of type `mediaProjection` (the
 * system requires exactly this type on API 34+).
 *
 * Two shapes of sharing, both cropped from the same captured frame (§63 «настолько полно,
 * насколько позволяет ОС»):
 *  - **весь экран** — output enabled from the start;
 *  - **область** — output starts paused, the first frame goes to [listener] for the picker,
 *    and the chosen rectangle crops every frame afterwards.
 *
 * «Приложение» Android does not provide at all — the activity shows the honest refusal.
 * Like [NativePlayer], the projection lives in process scope: the activity is replaced on a
 * rotation, the share is not.
 */
class ScreenShareService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null

    // §66 slice6б: audio-only mode (system sound without a screen share) and its recorder.
    private var audioOnlyMode = false

    @Volatile
    private var playbackRecord: AudioRecord? = null
    private var audioThread: Thread? = null

    // §66 slice6в: one chosen application's recorder (per-UID playback capture).
    @Volatile
    private var appRecord: AudioRecord? = null
    private var appThread: Thread? = null

    @Volatile private var outputEnabled = false
    @Volatile private var region: Rect? = null
    @Volatile private var firstFrameDelivered = false
    private var cleanedUp = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The projection died (system tile, screen recording stopped by the user, or our
            // own stop): drop the surface, leave the foreground state and end the share so
            // viewers are not left hanging.
            val owner = controller
            val weAreSharer = owner != null &&
                owner.state().room?.screenShare?.sharedByInstallationId == owner.identity.installationId
            cleanup()
            if (weAreSharer) runCatching { owner.stopScreenShare() }
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val output = intent?.getBooleanExtra(EXTRA_OUTPUT, true) ?: true
        val audioOnly = intent?.getBooleanExtra(EXTRA_AUDIO_ONLY, false) ?: false
        startAsForeground()
        // A second start (surface switch) replaces the previous projection.
        cleanup()
        instance = this
        cleanedUp = false
        firstFrameDelivered = false
        region = null
        outputEnabled = output
        audioOnlyMode = audioOnly
        if (code != Activity.RESULT_OK || data == null) {
            failAndStop("Не удалось получить разрешение на захват экрана")
            return START_NOT_STICKY
        }

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val created = runCatching { manager.getMediaProjection(code, data) }.getOrNull()
        if (created == null) {
            failAndStop("Не удалось начать показ: разрешение отозвано")
            return START_NOT_STICKY
        }
        projection = created
        created.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        if (audioOnly) {
            // §66 slice6б: the projection exists only to authorize the playback capture —
            // no display, no frames, just the sound recorders.
            reconcileSystemAudio()
            reconcileAppAudio()
            reconcileStopSelf()
            return START_NOT_STICKY
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            failAndStop("Не удалось определить размер экрана")
            return START_NOT_STICKY
        }
        val reader = ImageReader.newInstance(
            metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 3,
        )
        imageReader = reader
        val thread = HandlerThread("pupu-screen-reader").apply { start() }
        readerThread = thread
        val handler = Handler(thread.looper)
        reader.setOnImageAvailableListener({ reader -> onFrame(reader) }, handler)
        virtualDisplay = created.createVirtualDisplay(
            "pupu-watch-share",
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
        if (virtualDisplay == null) {
            failAndStop("Не удалось создать поверхность показа")
        }
        reconcileSystemAudio()
        reconcileAppAudio()
        reconcileStopSelf()
        return START_NOT_STICKY
    }

    /**
     * §66 slices6б/6в: create or release a playback-capture recorder so it matches its
     * wanted flag (system = everything, app = one chosen UID). Safe to call from a render
     * pass — it never asks for consent (the projection must already exist) and does
     * nothing when the state already matches.
     */
    private fun reconcileSystemAudio() {
        val wanted = wantSystemAudio && projection != null
        if (wanted && playbackRecord == null) {
            val config = playbackConfig(null) ?: return
            val record = buildPlaybackRecord(config) ?: return
            playbackRecord = record
            audioThread = Thread({ pumpPcm(record, AudioMixer.SOURCE_SYSTEM) { playbackRecord === it } }, "pupu-system-audio").apply {
                isDaemon = true
                start()
            }
        } else if (!wanted && playbackRecord != null) {
            val record = playbackRecord
            playbackRecord = null
            audioThread = null
            runCatching { record?.stop() }
            runCatching { record?.release() }
            reconcileStopSelf()
        }
    }

    /** §66 slice6в: the same recorder limited to one application's UID (API29+). */
    private fun reconcileAppAudio() {
        val uid = appAudioUid
        val wanted = wantAppAudio && uid != null && projection != null
        if (wanted && appRecord == null) {
            val config = playbackConfig(uid) ?: return
            val record = buildPlaybackRecord(config) ?: return
            appRecord = record
            appThread = Thread({ pumpPcm(record, AudioMixer.SOURCE_APP) { appRecord === it } }, "pupu-app-audio").apply {
                isDaemon = true
                start()
            }
        } else if (!wanted && appRecord != null) {
            val record = appRecord
            appRecord = null
            appThread = null
            runCatching { record?.stop() }
            runCatching { record?.release() }
            reconcileStopSelf()
        }
    }

    /** An audio-only service exists for the sound only — no wanted source left, no service. */
    private fun reconcileStopSelf() {
        if (audioOnlyMode && playbackRecord == null && appRecord == null) stopSelf()
    }

    /** The playback-capture configuration for the projection; null (with an honest Toast)
     *  when the device cannot do it at all. */
    private fun playbackConfig(uid: Int?): AudioPlaybackCaptureConfiguration? {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Звук системы доступен с Android10", Toast.LENGTH_LONG).show()
            return null
        }
        val current = projection ?: return null
        return runCatching {
            val builder = AudioPlaybackCaptureConfiguration.Builder(current)
            if (uid != null) builder.addMatchingUid(uid)
            builder.build()
        }.getOrElse { null }
    }

    /** A started recorder at the stream's format, or null (with an honest Toast). */
    private fun buildPlaybackRecord(config: AudioPlaybackCaptureConfiguration): AudioRecord? {
        val record = runCatching {
            val format = AudioFormat.Builder()
                .setSampleRate(AudioStreamSpec.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(AudioStreamSpec.FRAME_SAMPLES * 4)
                .build()
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            Toast.makeText(this, "Не удалось захватить звук", Toast.LENGTH_LONG).show()
            return null
        }
        if (record.sampleRate != AudioStreamSpec.SAMPLE_RATE) {
            val rate = record.sampleRate
            record.release()
            Toast.makeText(this, "Звук: $rate Гц вместо ${AudioStreamSpec.SAMPLE_RATE} — не поддерживается", Toast.LENGTH_LONG).show()
            return null
        }
        record.startRecording()
        return record
    }

    /** The capture's own thread: LE16 frames straight into the shared mixer. */
    private fun pumpPcm(record: AudioRecord, sourceId: String, isCurrent: (AudioRecord) -> Boolean) {
        val raw = ByteArray(AudioStreamSpec.FRAME_SAMPLES * 2)
        val pcm = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
        while (isCurrent(record)) {
            var read = 0
            while (read < raw.size && isCurrent(record)) {
                val n = record.read(raw, read, raw.size - read)
                if (n <= 0) break
                read += n
            }
            if (read < raw.size) break
            for (i in pcm.indices) {
                pcm[i] = ((raw[i * 2 + 1].toInt() shl 8) or (raw[i * 2].toInt() and 0xFF)).toShort()
            }
            VoiceSender.mixer.submit(sourceId, pcm)
        }
    }

    /** One frame from the display: drop it unless someone is waiting, or hand the first one
     *  to the region picker while the output is still paused. */
    private fun onFrame(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        image.use {
            if (!outputEnabled) {
                if (firstFrameDelivered) return
                val owner = listener ?: return
                firstFrameDelivered = true
                val bitmap = runCatching { it.toBitmap() }.getOrNull() ?: return
                owner.onFirstFrame(bitmap)
                return
            }
            val owner = controller ?: return
            if (!owner.screenCaptureWanted()) return
            val bitmap = runCatching { it.toBitmap() }.getOrNull() ?: return
            val cropped = runCatching { crop(bitmap) }.getOrDefault(bitmap)
            try {
                val jpeg = encodeFrame(cropped)
                // The sharer's own preview: the same bytes the viewers would receive (§123).
                runCatching { owner.onScreenPreview?.invoke(jpeg) }
                owner.screenFrameReady(jpeg)
            } finally {
                if (cropped !== bitmap) cropped.recycle()
                bitmap.recycle()
            }
        }
    }

    private fun crop(bitmap: Bitmap): Bitmap {
        val rect = region ?: return bitmap
        val left = rect.left.coerceIn(0, bitmap.width - 1)
        val top = rect.top.coerceIn(0, bitmap.height - 1)
        val width = (rect.width()).coerceIn(1, bitmap.width - left)
        val height = (rect.height()).coerceIn(1, bitmap.height - top)
        if (left == 0 && top == 0 && width == bitmap.width && height == bitmap.height) return bitmap
        return Bitmap.createBitmap(bitmap, left, top, width, height)
    }

    /** The region was picked: start cropping and start producing frames. */
    fun applyRegion(rect: Rect) {
        region = rect
        outputEnabled = true
    }

    private fun failAndStop(message: String) {
        listener?.onProjectionError(message)
        stopSelf()
    }

    override fun onDestroy() {
        val owner = controller
        val callbackHandled = cleanedUp
        cleanup()
        // §123 «корректное завершение»: a service destroyed without the projection callback
        // (stopService from the UI, the system reclaiming it) must not leave the room
        // announcing a share nobody produces. The callback path sent its own stop before
        // stopSelf(), so it does not double the command here.
        if (!callbackHandled) {
            val weAreSharer = owner != null &&
                owner.state().room?.screenShare?.sharedByInstallationId == owner.identity.installationId
            if (weAreSharer) runCatching { owner.stopScreenShare() }
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cleanup() {
        if (cleanedUp) return
        cleanedUp = true
        outputEnabled = false
        playbackRecord?.let { record ->
            playbackRecord = null
            audioThread = null
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        appRecord?.let { record ->
            appRecord = null
            appThread = null
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { projection?.stop() }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        projection = null
        virtualDisplay = null
        imageReader = null
        readerThread?.quitSafely()
        readerThread = null
        if (instance === this) instance = null
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Показ экрана", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Pupu Watch")
            .setContentText("Идёт показ экрана")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(tap)
            .setOngoing(true)
            .build()
    }

    /** RGBA_8888 row padding handled the way the platform documents it. */
    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val full = Bitmap.createBitmap(
            width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888,
        )
        full.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) {
            full
        } else {
            val tight = Bitmap.createBitmap(full, 0, 0, width, height)
            full.recycle()
            tight
        }
    }

    /** Same shape as the desktop encoder: ≤1280 wide, q55, oversized frames re-encoded at q35. */
    private fun encodeFrame(source: Bitmap): ByteArray {
        val scaled = scaleToWidth(source, STREAM_MAX_WIDTH)
        try {
            val primary = compress(scaled, SCREEN_JPEG_QUALITY)
            return if (primary.size > MAX_SCREEN_FRAME_BYTES) {
                compress(scaled, LOW_SCREEN_JPEG_QUALITY)
            } else {
                primary
            }
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    private fun scaleToWidth(source: Bitmap, maxWidth: Int): Bitmap {
        if (source.width <= maxWidth) return source
        val height = (source.height.toLong() * maxWidth / source.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, maxWidth, height, true)
    }

    private fun compress(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(64 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    companion object {
        private const val CHANNEL_ID = "pupu-screen-share"
        private const val NOTIFICATION_ID = 42
        private const val EXTRA_RESULT_CODE = "pupu.resultCode"
        private const val EXTRA_RESULT_DATA = "pupu.resultData"
        private const val EXTRA_OUTPUT = "pupu.output"

        /** Longest edge the screen stream keeps — mirrors the desktop encoder. */
        private const val STREAM_MAX_WIDTH = 1280
        private const val SCREEN_JPEG_QUALITY = 55
        private const val LOW_SCREEN_JPEG_QUALITY = 35
        private const val MAX_SCREEN_FRAME_BYTES = 96 * 1024

        /** The activity installs the controller (it survives rotations via the retained one). */
        @Volatile
        var controller: RoomClientController? = null

        /** Set while the region picker waits for the first frame; the activity clears it. */
        @Volatile
        var listener: Listener? = null

        @Volatile
        private var instance: ScreenShareService? = null

        val active: Boolean get() = instance != null

        fun start(context: Context, resultCode: Int, resultData: Intent, outputEnabled: Boolean) {
            val intent = Intent(context, ScreenShareService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
                .putExtra(EXTRA_OUTPUT, outputEnabled)
            context.startForegroundService(intent)
        }

        /** The region was picked in the activity: crop to it and start producing frames. */
        fun applyRegion(rect: Rect) {
            instance?.applyRegion(rect)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenShareService::class.java))
        }

        private const val EXTRA_AUDIO_ONLY = "pupu.audioOnly"

        /** §66: whether «Системный звук» wants the playback capture (the activity's toggles). */
        @Volatile
        private var wantSystemAudio = false

        /** §66 slice6в: whether «Звук приложения» wants its per-UID recorder, and for whom. */
        @Volatile
        private var wantAppAudio = false

        @Volatile
        private var appAudioUid: Int? = null

        /** True while the system-sound recorder is actually running. */
        val systemAudioActive: Boolean
            get() = instance?.playbackRecord != null

        /** True while the chosen application's recorder is actually running. */
        val appAudioActive: Boolean
            get() = instance?.appRecord != null

        /** Toggle from a render pass: reconciles an existing projection, never consents. */
        fun setSystemAudioWanted(wanted: Boolean) {
            wantSystemAudio = wanted
            val current = instance ?: return
            current.reconcileSystemAudio()
            current.reconcileStopSelf()
        }

        /** The application was picked (or released): reconcile the per-UID recorder. */
        fun setAppAudioWanted(wanted: Boolean, uid: Int?) {
            wantAppAudio = wanted
            appAudioUid = uid
            val current = instance ?: return
            current.reconcileAppAudio()
            current.reconcileStopSelf()
        }

        /** System sound without a screen share: the consent was already answered. */
        fun startForAudio(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenShareService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_OUTPUT, false)
                .putExtra(EXTRA_AUDIO_ONLY, true)
            context.startForegroundService(intent)
        }
    }

    /** What the activity needs from the projection while picking a region. */
    interface Listener {
        fun onFirstFrame(bitmap: Bitmap)

        fun onProjectionError(message: String)
    }
}
