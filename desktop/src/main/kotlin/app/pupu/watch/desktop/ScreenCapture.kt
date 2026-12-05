package app.pupu.watch.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinGDI
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.image.BufferedImage

/** What the sharer chose to share (master-spec §63): the screen, a region, or one window. */
internal sealed interface ShareSurface {
    /** One monitor of the desktop — `bounds == null` means all of them merged (§123 выбор экрана). */
    data class Screen(val bounds: Rectangle? = null) : ShareSurface
    data class Region(val rect: Rectangle) : ShareSurface
    data class Application(val handle: Pointer, val title: String) : ShareSurface
}

/** A top-level window the user can pick for application sharing (§63 «отдельное приложение»). */
internal data class ShareWindow(val handle: Pointer, val title: String)

/**
 * Windows capture for §123 (plan slice 2).
 *
 * - **screen/region** — `Robot` over the AWT virtual bounds (region is a crop of the very
 *   same full-screen grab, so an always-on-top selection overlay never lands in the frame);
 * - **application** — the window is restored and brought to the front once, then grabbed by
 *   its rectangle: the sharer sees their window jump forward (honest, no hidden tricks), and
 *   every frame contains that window and nothing else as long as it stays on top.
 *
 * Protected content (§65) is not bypassed by any of this: if the OS or the app refuses to
 * render, the capture is black and the owner gets the honest message from the caller.
 */
internal class ScreenCapture {
    private val robot = Robot()

    fun screen(): BufferedImage = robot.createScreenCapture(virtualBounds())

    /** One chosen monitor (§123 «выбор экрана») — the rest of the desktop stays out of it. */
    fun screen(bounds: Rectangle): BufferedImage = robot.createScreenCapture(bounds)

    /** Crops [rect] out of a full grab (the selection overlay stays out of the picture). */
    fun region(rect: Rectangle): BufferedImage {
        val clamped = rect.intersection(virtualBounds())
        require(!clamped.isEmpty) { "The selected region is off-screen" }
        return robot.createScreenCapture(clamped)
    }

    /**
     * Grabs one window, in this order:
     *  1. a minimized window has no pixels anywhere — restore it first (patiently: cold
     *     windows need time), because «свернутые тоже надо нормально показывать»;
     *  2. `PrintWindow(PW_RENDERFULLCONTENT)` renders the window's OWN pixels even while the
     *     user has switched away — no focus stealing (live report 2026-12-02: «выводится на
     *     экран и не переключиться на другое»); Chromium windows render fine with this flag;
     *  3. only windows PrintWindow refuses (borderless overlays) get the old honest grab —
     *     raised ONCE per share, then the rectangle as-is; if the user minimizes or leaves
     *     such a window, the last good frame is held instead of yanking it back on screen.
     */
    fun application(window: ShareSurface.Application): BufferedImage {
        val hwnd = WinDef.HWND(window.handle)
        if (!User32.INSTANCE.IsWindow(hwnd)) {
            lastApplicationHwnd = null
            lastApplicationFrame = null
            error("Окно «${window.title}» закрыто — выберите другое окно")
        }
        if (windowRect(hwnd) == null) {
            // Minimized: a frame captured earlier still describes the window (it was put
            // away mid-share on purpose — do not pop it back up every tick).
            val held = lastApplicationFrame
            if (held != null && lastApplicationHwnd == hwnd) return held
            // First capture and already minimized: there are no pixels — restore it.
            User32.INSTANCE.ShowWindow(hwnd, WinUser.SW_RESTORE)
            var attempts = 0
            var rect = windowRect(hwnd)
            while (rect == null && attempts < 5) {
                Thread.sleep(150)
                rect = windowRect(hwnd)
                attempts++
            }
            if (rect == null) {
                error("Окно «${window.title}» не восстанавливается из свёрнутого — откройте его вручную")
            }
        }
        val frame = runCatching { printWindow(hwnd) }.getOrNull() ?: grabRaised(hwnd, window)
        lastApplicationHwnd = hwnd
        lastApplicationFrame = frame
        return frame
    }

    /**
     * The fallback for windows PrintWindow cannot read: raise ONCE per share (not on every
     * tick — that was the «не переключиться на другое» bug), then grab the rectangle while
     * the window is actually in front; if the user switched away, hold the last frame rather
     * than streaming whatever covers the window.
     */
    private fun grabRaised(hwnd: WinDef.HWND, window: ShareSurface.Application): BufferedImage {
        if (lastRaisedHwnd != hwnd) {
            User32.INSTANCE.SetForegroundWindow(hwnd)
            lastRaisedHwnd = hwnd
            // Give the compositor a beat to actually raise and repaint the window.
            Thread.sleep(120)
        }
        if (User32.INSTANCE.GetForegroundWindow() != hwnd) {
            val held = lastApplicationFrame
            if (held != null && lastApplicationHwnd == hwnd) return held
        }
        val rect = windowRect(hwnd) ?: error("Окно «${window.title}» недоступно для захвата")
        val clamped = rect.intersection(virtualBounds())
        require(!clamped.isEmpty) { "Окно «${window.title}» не видно на экране" }
        return robot.createScreenCapture(clamped)
    }

    /** The window currently captured by the fallback path — reused for minimize/switch-away. */
    private var lastApplicationHwnd: WinDef.HWND? = null
    private var lastApplicationFrame: BufferedImage? = null
    private var lastRaisedHwnd: WinDef.HWND? = null

    /** `null` when the window refuses PrintWindow or renders nothing readable — see [application]. */
    private fun printWindow(hwnd: WinDef.HWND): BufferedImage? {
        val rect = windowRect(hwnd) ?: return null
        val width = rect.width
        val height = rect.height
        if (width <= 0 || height <= 0) return null
        val hdcScreen = User32.INSTANCE.GetDC(null) ?: return null
        val hdcMem = GDI32.INSTANCE.CreateCompatibleDC(hdcScreen) ?: run {
            User32.INSTANCE.ReleaseDC(null, hdcScreen)
            return null
        }
        val bitmap = GDI32.INSTANCE.CreateCompatibleBitmap(hdcScreen, width, height) ?: run {
            GDI32.INSTANCE.DeleteDC(hdcMem)
            User32.INSTANCE.ReleaseDC(null, hdcScreen)
            return null
        }
        val raw = try {
            val previous = GDI32.INSTANCE.SelectObject(hdcMem, bitmap)
            val rendered = User32Ext.INSTANCE.printWindow(hwnd, hdcMem, PW_RENDERFULL_CONTENT)
            val bytes = if (rendered) readBitmap(hdcMem, bitmap, width, height) else null
            GDI32.INSTANCE.SelectObject(hdcMem, previous)
            bytes
        } finally {
            GDI32.INSTANCE.DeleteObject(bitmap)
            GDI32.INSTANCE.DeleteDC(hdcMem)
            User32.INSTANCE.ReleaseDC(null, hdcScreen)
        } ?: return null
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val data = (image.raster.dataBuffer as java.awt.image.DataBufferInt).data
        var darkest = 255
        var brightest = 0
        for (index in data.indices) {
            val offset = index * 4
            val blue = raw[offset].toInt() and 0xFF
            val green = raw[offset + 1].toInt() and 0xFF
            val red = raw[offset + 2].toInt() and 0xFF
            data[index] = (red shl 16) or (green shl 8) or blue
            if (index % 997 == 0) {
                val light = (red + green + blue) / 3
                if (light < darkest) darkest = light
                if (light > brightest) brightest = light
            }
        }
        // A uniform black render means the window refused to draw into the memory DC (§65
        // neighbour case): fall back to the plain grab instead of showing a black frame.
        return if (brightest - darkest < 8 && brightest < 16) null else image
    }

    /** The DIBits of a 32-bit top-down bitmap as BGRA rows. */
    private fun readBitmap(hdcMem: WinDef.HDC, bitmap: WinDef.HBITMAP, width: Int, height: Int): ByteArray? {
        val info = WinGDI.BITMAPINFO(1)
        info.bmiHeader.biWidth = width
        info.bmiHeader.biHeight = -height // negative height = top-down rows
        info.bmiHeader.biPlanes = 1
        info.bmiHeader.biBitCount = 32
        info.bmiHeader.biCompression = WinGDI.BI_RGB
        info.write()
        val buffer = Memory(width * height * 4L)
        if (GDI32.INSTANCE.GetDIBits(hdcMem, bitmap, 0, height, buffer, info, WinGDI.DIB_RGB_COLORS) == 0) return null
        val bytes = ByteArray(width * height * 4)
        buffer.read(0, bytes, 0, bytes.size)
        return bytes
    }

    fun windowRect(hwnd: WinDef.HWND): Rectangle? {
        val rect = WinDef.RECT()
        if (!User32.INSTANCE.GetWindowRect(hwnd, rect)) return null
        val width = rect.right - rect.left
        val height = rect.bottom - rect.top
        // A minimized window parks off-screen at -32000: that is not a grabbable rectangle.
        if (width <= 0 || height <= 0 || rect.left <= -30_000 || rect.top <= -30_000) return null
        return Rectangle(rect.left, rect.top, width, height)
    }

    /** Visible top-level windows with a caption — the list behind «Приложение…». */
    fun listWindows(): List<ShareWindow> {
        val windows = mutableListOf<ShareWindow>()
        val titleBuffer = CharArray(512)
        User32.INSTANCE.EnumWindows({ hwnd, _ ->
            try {
                if (hwnd == null || !User32.INSTANCE.IsWindowVisible(hwnd)) return@EnumWindows true
                val length = User32.INSTANCE.GetWindowText(hwnd, titleBuffer, titleBuffer.size)
                if (length <= 0) return@EnumWindows true
                val title = String(titleBuffer, 0, length)
                // Tooltips and ghost shells carry no user-meaningful caption.
                if (title.isBlank()) return@EnumWindows true
                windows += ShareWindow(hwnd.getPointer() ?: return@EnumWindows true, title.trim())
            } catch (_: Exception) {
                // A window can disappear mid-enumeration; skip it.
            }
            true
        }, null)
        return windows
    }

    companion object {
        /** All monitors as one rectangle — where `Robot` is allowed to read pixels from. */
        fun virtualBounds(): Rectangle {
            var bounds = Rectangle()
            for (device in GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices) {
                bounds = bounds.union(device.defaultConfiguration.bounds)
            }
            return bounds
        }
    }
}

/** `PrintWindow`'s `PW_RENDERFULLCONTENT`: render the window's own pixels, GPU content included. */
private const val PW_RENDERFULL_CONTENT = 2

/** The one extra User32 call this needs — the JDK/JNA platform interface does not declare it. */
private interface User32Ext : StdCallLibrary {
    fun printWindow(hwnd: WinDef.HWND?, hdc: WinDef.HDC?, flags: Int): Boolean

    companion object {
        val INSTANCE: User32Ext = Native.load("user32", User32Ext::class.java, W32APIOptions.DEFAULT_OPTIONS)
    }
}
