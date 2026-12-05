package app.pupu.watch.desktop

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.util.Locale

/**
 * §80 (разрез 1б): the floating window's CHROME — «без рамки» and «зажал Alt — клики сквозь».
 *
 * Both are done by flipping user32 style bits on the LIVE window: Swing must never recreate
 * the peer (`dispose` + `setUndecorated` destroys the CEF browser and the JavaFX video — the
 * lesson cinema mode already paid for). Every native call is guarded: on any refusal the mode
 * keeps its previous state, so the checkbox in the floating bar stays the manual fallback.
 *
 * Windows-only: elsewhere every entry point is a harmless `false`.
 */
internal class FloatingChrome(private val window: java.awt.Frame) {

    /** Full original GWL_STYLE — restoring the frame puts it back verbatim. */
    private var savedStyle: Int? = null
    private var frameless = false
    private var clickThrough = false

    /** System-wide Alt watcher: with focus on ANOTHER app our own key bindings never see it. */
    private var onAlt: ((Boolean) -> Unit)? = null
    private var hook: WinUser.HHOOK? = null

    /** A GC'd hook callback would silently kill keyboard input everywhere — hold it hard. */
    private var hookProc: WinUser.HOOKPROC? = null

    /** Hides the title bar (keeping the resize frame) without touching Swing's peer. */
    fun setFrameless(on: Boolean): Boolean {
        if (!isWindows) return false
        if (on == frameless) return true
        val hwnd = hwndOf() ?: return false
        val ok = runCatching {
            val current = User32.INSTANCE.GetWindowLong(hwnd, GWL_STYLE)
            if (on) savedStyle = current
            val target = if (on) {
                current and (WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or WS_MAXIMIZEBOX).inv()
            } else {
                savedStyle ?: (current or WS_CAPTION)
            }
            User32.INSTANCE.SetWindowLong(hwnd, GWL_STYLE, target)
            // FRAMECHANGED makes Windows recompute the non-client area right now — without it
            // the old title bar keeps a dead strip at the top of the window.
            User32.INSTANCE.SetWindowPos(
                hwnd, null, 0, 0, 0, 0,
                SWP_FRAMECHANGED or SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER,
            )
            true
        }.getOrDefault(false)
        if (ok) frameless = on
        return ok
    }

    /**
     * §80 «пропуск кликов поверх видео» (решение пользователя): while Alt is held the window
     * passes every click through to whatever is under it; releasing Alt restores input — no
     * way to get stuck, no focus to re-acquire. WS_EX_TRANSPARENT needs a layered window, so
     * WS_EX_LAYERED comes along for the ride (the opacity slider wants it anyway).
     */
    fun setClickThrough(on: Boolean): Boolean {
        if (!isWindows) return false
        if (on == clickThrough) return true
        val hwnd = hwndOf() ?: return false
        val ok = runCatching {
            val current = User32.INSTANCE.GetWindowLong(hwnd, GWL_EXSTYLE)
            val target = if (on) {
                current or WS_EX_LAYERED or WS_EX_TRANSPARENT
            } else {
                current and WS_EX_TRANSPARENT.inv()
            }
            User32.INSTANCE.SetWindowLong(hwnd, GWL_EXSTYLE, target)
            User32.INSTANCE.SetWindowPos(
                hwnd, null, 0, 0, 0, 0,
                SWP_FRAMECHANGED or SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER,
            )
            true
        }.getOrDefault(false)
        if (ok) clickThrough = on
        return ok
    }

    /**
     * Starts watching Alt system-wide (low-level keyboard hook); [onState] reports true
     * while Alt is held. Callbacks arrive on the installing thread's message pump — the AWT
     * event thread — so the hook flips styles on the window safely. Install failure (hook
     * denied by the OS) simply disables the feature.
     */
    fun startAltWatcher(onState: (Boolean) -> Unit): Boolean {
        if (!isWindows) return false
        if (hook != null) return true
        onAlt = onState
        val proc = object : WinUser.HOOKPROC {
            // HOOKPROC is an empty marker — JNA takes the method we add here as the
            // native signature (same pattern as jna-platform's own hook tests).
            fun callback(nCode: Int, wParam: WinDef.WPARAM?, lParam: WinDef.LPARAM?): WinDef.LRESULT {
                runCatching {
                    if (nCode >= 0 && wParam != null && lParam != null) {
                        val message = wParam.toLong().toInt() // Number.longValue — Kotlin maps it to toLong()
                        if (message == WM_KEYDOWN || message == WM_KEYUP ||
                            message == WM_SYSKEYDOWN || message == WM_SYSKEYUP
                        ) {
                            val vk = Pointer(lParam.toLong()).getInt(0) // KBDLLHOOKSTRUCT.vkCode
                            if (vk == VK_MENU) {
                                val down = message == WM_KEYDOWN || message == WM_SYSKEYDOWN
                                onAlt?.invoke(down)
                            }
                        }
                    }
                }
                return User32.INSTANCE.CallNextHookEx(null, nCode, wParam, lParam)
            }
        }
        hookProc = proc
        val installed = runCatching {
            // hMod NULL + thread 0 is the documented recipe for low-level hooks in-process.
            User32.INSTANCE.SetWindowsHookEx(WH_KEYBOARD_LL, proc, null, 0)
        }.getOrNull()
        hook = installed
        if (installed == null) {
            hookProc = null
            onAlt = null
        }
        return installed != null
    }

    fun stopAltWatcher() {
        hook?.let { handle -> runCatching { User32.INSTANCE.UnhookWindowsHookEx(handle) } }
        hook = null
        hookProc = null
        onAlt = null
    }

    /** The frame's HWND — by title (the pattern already proven in [ScreenCapture]). */
    private fun hwndOf(): WinDef.HWND? {
        val wanted = window.title ?: return null
        var found: WinDef.HWND? = null
        val buffer = CharArray(512)
        runCatching {
            User32.INSTANCE.EnumWindows({ hwnd, _ ->
                if (hwnd == null) return@EnumWindows true
                val length = User32.INSTANCE.GetWindowText(hwnd, buffer, buffer.size)
                if (length > 0 && String(buffer, 0, length) == wanted) {
                    found = hwnd
                    return@EnumWindows false
                }
                true
            }, null)
        }
        return found
    }

    companion object {
        val isWindows: Boolean =
            System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).startsWith("win")

        const val GWL_STYLE = -16
        const val GWL_EXSTYLE = -20

        const val WS_CAPTION = 0x00C00000
        const val WS_SYSMENU = 0x00080000
        const val WS_MINIMIZEBOX = 0x00020000
        const val WS_MAXIMIZEBOX = 0x00010000
        const val WS_EX_LAYERED = 0x00080000
        const val WS_EX_TRANSPARENT = 0x00000020

        const val SWP_NOSIZE = 0x0001
        const val SWP_NOMOVE = 0x0002
        const val SWP_NOZORDER = 0x0004
        const val SWP_FRAMECHANGED = 0x0020

        const val WH_KEYBOARD_LL = 13
        const val WM_KEYDOWN = 0x0100
        const val WM_KEYUP = 0x0101
        const val WM_SYSKEYDOWN = 0x0104
        const val WM_SYSKEYUP = 0x0105
        const val VK_MENU = 0x12
    }
}
