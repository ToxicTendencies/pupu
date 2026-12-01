package app.pupu.watch.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * The one JPEG encoder of the desktop side: the page capture (§122) and the screen capture
 * (§123) share it so both streams leave the device in the same shape.
 *
 * Screenshots arrive as ARGB and the JDK JPEG writer refuses images with an alpha channel,
 * so anything non-RGB is composited onto black (the backdrop of both the page card and the
 * screen) before writing.
 */
internal object Jpeg {
    fun encode(image: BufferedImage, quality: Float = 0.70f): ByteArray {
        val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) {
            image
        } else {
            val flattened = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
            val g = flattened.createGraphics()
            try {
                g.color = java.awt.Color.BLACK
                g.fillRect(0, 0, image.width, image.height)
                g.drawImage(image, 0, 0, null)
            } finally {
                g.dispose()
            }
            flattened
        }
        val out = ByteArrayOutputStream(64 * 1024)
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        try {
            writer.output = ImageIO.createImageOutputStream(out)
            val params = writer.defaultWriteParam
            params.compressionMode = ImageWriteParam.MODE_EXPLICIT
            params.compressionQuality = quality
            writer.write(null, IIOImage(rgb, null, null), params)
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }
}
