package app.pupu.watch.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.pupu.watch.core.playback.MediaSource
import java.io.InputStream

/**
 * Serves a picked `content://` video straight from its provider (master-spec §121): no copy is
 * made, the room only ever learns a descriptor while the bytes stay on this device and are read
 * by whoever requests a range.
 *
 * The size must be known up front — a pipe without a length cannot answer `Range` requests, so
 * [open] returns null and the caller shows an honest error instead of a player that hangs.
 */
class ContentUriMediaSource private constructor(
    private val context: Context,
    val uri: Uri,
    override val length: Long,
    override val contentType: String,
) : MediaSource {

    override fun openStream(offset: Long): InputStream {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Файл недоступен")
        try {
            var remaining = offset
            while (remaining > 0) {
                val skipped = stream.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                    continue
                }
                // Providers backed by a pipe report skip() == 0: fall back to reading.
                if (stream.read() < 0) break
                remaining--
            }
        } catch (failure: Throwable) {
            stream.close()
            throw failure
        }
        return stream
    }

    override fun close() = Unit

    companion object {
        /** Resolves the display name, size and mime of [uri], or null when the size is unknown. */
        fun open(context: Context, uri: Uri): ContentUriMediaSource? {
            val resolver = context.contentResolver
            var name: String? = null
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
            if (size <= 0) {
                size = runCatching {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                }.getOrDefault(-1L)
            }
            if (size <= 0) return null
            val mime = resolver.getType(uri)?.takeIf { it.contains('/') } ?: "video/mp4"
            return ContentUriMediaSource(context, uri, size, mime)
        }
    }
}
