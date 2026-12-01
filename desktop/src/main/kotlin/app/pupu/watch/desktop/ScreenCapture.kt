package app.pupu.watch.desktop

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.image.BufferedImage

/** What the sharer chose to share (master-spec §63): the screen, a region, or one window. */
internal sealed interface ShareSurface {
    data object Screen : ShareSurface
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

    /** Crops [rect] out of a full grab (the selection overlay stays out of the picture). */
    fun region(rect: Rectangle): BufferedImage {
        val clamped = rect.intersection(virtualBounds())
        require(!clamped.isEmpty) { "The selected region is off-screen" }
        return robot.createScreenCapture(clamped)
    }

    /** Brings the chosen window forward (restoring it if minimized) and grabs its rectangle. */
    fun application(window: ShareSurface.Application): BufferedImage {
        val hwnd = WinDef.HWND(window.handle)
        if (windowRect(hwnd) == null) {
            // Minimized windows park off-screen at -32000: restore before anything else.
            User32.INSTANCE.ShowWindow(hwnd, WinUser.SW_RESTORE)
            Thread.sleep(150)
        }
        User32.INSTANCE.SetForegroundWindow(hwnd)
        // Give the compositor a beat to actually raise and repaint the window.
        Thread.sleep(120)
        val rect = windowRect(hwnd) ?: error("Окно «${window.title}» недоступно для захвата")
        val clamped = rect.intersection(virtualBounds())
        require(!clamped.isEmpty) { "Окно «${window.title}» не видно на экране" }
        return robot.createScreenCapture(clamped)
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
