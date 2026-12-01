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
import app.pupu.watch.client.RoomClientController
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
        startAsForeground()
        // A second start (surface switch) replaces the previous projection.
        cleanup()
        instance = this
        cleanedUp = false
        firstFrameDelivered = false
        region = null
        outputEnabled = output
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
        return START_NOT_STICKY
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
    }

    /** What the activity needs from the projection while picking a region. */
    interface Listener {
        fun onFirstFrame(bitmap: Bitmap)

        fun onProjectionError(message: String)
    }
}
