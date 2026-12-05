package app.pupu.watch.desktop

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.geom.Area
import javax.swing.JComponent
import javax.swing.JWindow

/**
 * The live selection frame of a shared region (§123 «область», live wishes 2026-12-02):
 * a red dashed outline with **Photoshop-style handles** — eight nodes for resizing, drag
 * anywhere else to move — that stays on screen while the share runs and makes the capture
 * follow instantly.
 *
 * Everything (outline, handles, caption) is drawn strictly OUTSIDE the captured rectangle,
 * so the frame never lands in the frames; the window is SHAPED to just that band — clicks
 * elsewhere reach the applications below instead of being eaten by a transparent overlay.
 */
internal class RegionOverlay(
    initial: Rectangle,
    private val onMoved: (Rectangle) -> Unit,
) : JWindow() {

    @Volatile
    private var region = Rectangle(initial)

    /** What the overlay currently marks — the panel compares it before recreating anything. */
    fun currentRegion(): Rectangle = Rectangle(region)

    private enum class Handle(val dx: Int, val dy: Int) {
        NW(-1, -1), N(0, -1), NE(1, -1),
        E(1, 0),
        SE(1, 1), S(0, 1), SW(-1, 1),
        W(-1, 0),
    }

    private val marker = object : JComponent() {
        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val r = Rectangle(region)
            val origin = ScreenCapture.virtualBounds().location
            val x = r.x - origin.x
            val y = r.y - origin.y
            val right = x + r.width
            val bottom = y + r.height

            // Caption strip just ABOVE the region (outside it) — the affordance hint.
            g2.color = Color(0, 0, 0, 130)
            g2.fillRoundRect(x - 16, y - 36, r.width + 32, 20, 8, 8)
            g2.color = Color(255, 255, 255, 230)
            g2.font = g2.font.deriveFont(12f)
            g2.drawString("перетащите — перемещение · узлы — размер", x - 10, y - 21)

            // The dashed red outline, inflated so every pixel is OUTSIDE the capture.
            g2.color = Color(255, 64, 64)
            g2.stroke = BasicStroke(2.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(10f, 8f), 0f)
            g2.drawRect(x - 3, y - 3, r.width + 6, r.height + 6)

            // Eight handles (Photoshop-style nodes), each fully OUTSIDE the capture:
            // corners + edge midpoints of the selection.
            g2.color = Color(255, 255, 255, 235)
            g2.stroke = BasicStroke(1.5f)
            for (handle in Handle.entries) {
                val (hx, hy) = handlePoint(handle, x, y, r.width, r.height)
                g2.fillRect(hx, hy, HANDLE, HANDLE)
                g2.drawRect(hx, hy, HANDLE, HANDLE)
            }
            g2.dispose()
        }
    }

    init {
        isAlwaysOnTop = true
        background = Color(0, 0, 0, 0)
        contentPane.add(marker)
        bounds = ScreenCapture.virtualBounds()
        cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)

        var dragStart: Point? = null
        var dragBase: Rectangle? = null
        var dragHandle: Handle? = null
        marker.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val point = absolutePoint(e)
                dragStart = point
                dragBase = Rectangle(region)
                dragHandle = handleAt(point)
            }

            override fun mouseReleased(e: MouseEvent) {
                dragStart = null
                dragBase = null
                dragHandle = null
            }
        })
        marker.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                cursor = cursorFor(handleAt(absolutePoint(e)))
            }

            override fun mouseDragged(e: MouseEvent) {
                val start = dragStart ?: return
                val base = dragBase ?: return
                val now = absolutePoint(e)
                val dx = now.x - start.x
                val dy = now.y - start.y
                val handle = dragHandle
                val moved = if (handle != null) {
                    resize(base, handle, dx, dy)
                } else {
                    clampToDesktop(Rectangle(base.x + dx, base.y + dy, base.width, base.height))
                }
                if (moved != region) {
                    region = moved
                    updateShape()
                    marker.repaint()
                    onMoved(moved)
                }
            }
        })
        updateShape()
    }

    override fun setVisible(b: Boolean) {
        super.setVisible(b)
        if (b) {
            updateShape()
            marker.repaint()
        }
    }

    private fun absolutePoint(e: MouseEvent): Point {
        val origin = ScreenCapture.virtualBounds().location
        return Point(e.x + origin.x, e.y + origin.y)
    }

    /** The hit area is the band around the region (handles + outline) plus the caption strip. */
    private fun updateShape() {
        val origin = ScreenCapture.virtualBounds().location
        val r = Rectangle(region.x - origin.x, region.y - origin.y, region.width, region.height)
        val ring = Area(Rectangle(r.x - HANDLE - 4, r.y - HANDLE - 4, r.width + 2 * (HANDLE + 4), r.height + 2 * (HANDLE + 4)))
        ring.subtract(Area(r))
        ring.add(Area(Rectangle(r.x - 16, r.y - 36, r.width + 32, 22)))
        shape = ring
    }

    /** Handle position (component coordinates) — fully outside the captured rectangle. */
    private fun handlePoint(handle: Handle, x: Int, y: Int, width: Int, height: Int): Pair<Int, Int> = when (handle) {
        Handle.NW -> x - HANDLE to y - HANDLE
        Handle.N -> x + width / 2 - HANDLE / 2 to y - HANDLE
        Handle.NE -> x + width to y - HANDLE
        Handle.E -> x + width to y + height / 2 - HANDLE / 2
        Handle.SE -> x + width to y + height
        Handle.S -> x + width / 2 - HANDLE / 2 to y + height
        Handle.SW -> x - HANDLE to y + height
        Handle.W -> x - HANDLE to y + height / 2 - HANDLE / 2
    }

    private fun handleAt(point: Point): Handle? {
        val origin = ScreenCapture.virtualBounds().location
        val r = Rectangle(region.x - origin.x, region.y - origin.y, region.width, region.height)
        for (handle in Handle.entries) {
            val (hx, hy) = handlePoint(handle, r.x, r.y, r.width, r.height)
            // A little forgiveness around each node — handles are only 12px wide.
            if (Rectangle(hx - 3, hy - 3, HANDLE + 6, HANDLE + 6).contains(point)) return handle
        }
        return null
    }

    private fun cursorFor(handle: Handle?): Cursor = when (handle) {
        Handle.NW -> Cursor.getPredefinedCursor(Cursor.NW_RESIZE_CURSOR)
        Handle.N -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
        Handle.NE -> Cursor.getPredefinedCursor(Cursor.NE_RESIZE_CURSOR)
        Handle.E -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
        Handle.SE -> Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR)
        Handle.S -> Cursor.getPredefinedCursor(Cursor.S_RESIZE_CURSOR)
        Handle.SW -> Cursor.getPredefinedCursor(Cursor.SW_RESIZE_CURSOR)
        Handle.W -> Cursor.getPredefinedCursor(Cursor.W_RESIZE_CURSOR)
        null -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
    }

    /** Photoshop-style resize: the opposite corner/edge is the anchor, the dragged side moves. */
    private fun resize(base: Rectangle, handle: Handle, dx: Int, dy: Int): Rectangle {
        val desktop = ScreenCapture.virtualBounds()
        var x1 = base.x
        var y1 = base.y
        var x2 = base.x + base.width
        var y2 = base.y + base.height
        when (handle) {
            Handle.NW -> {
                x1 = (base.x + dx).coerceIn(desktop.x, x2 - MIN_SIZE)
                y1 = (base.y + dy).coerceIn(desktop.y, y2 - MIN_SIZE)
            }
            Handle.N -> y1 = (base.y + dy).coerceIn(desktop.y, y2 - MIN_SIZE)
            Handle.NE -> {
                x2 = (x2 + dx).coerceIn(x1 + MIN_SIZE, desktop.x + desktop.width)
                y1 = (base.y + dy).coerceIn(desktop.y, y2 - MIN_SIZE)
            }
            Handle.E -> x2 = (x2 + dx).coerceIn(x1 + MIN_SIZE, desktop.x + desktop.width)
            Handle.SE -> {
                x2 = (x2 + dx).coerceIn(x1 + MIN_SIZE, desktop.x + desktop.width)
                y2 = (y2 + dy).coerceIn(y1 + MIN_SIZE, desktop.y + desktop.height)
            }
            Handle.S -> y2 = (y2 + dy).coerceIn(y1 + MIN_SIZE, desktop.y + desktop.height)
            Handle.SW -> {
                x1 = (base.x + dx).coerceIn(desktop.x, x2 - MIN_SIZE)
                y2 = (y2 + dy).coerceIn(y1 + MIN_SIZE, desktop.y + desktop.height)
            }
            Handle.W -> x1 = (base.x + dx).coerceIn(desktop.x, x2 - MIN_SIZE)
        }
        return Rectangle(x1, y1, x2 - x1, y2 - y1)
    }

    private fun clampToDesktop(rect: Rectangle): Rectangle {
        val desktop = ScreenCapture.virtualBounds()
        val x = rect.x.coerceIn(desktop.x, desktop.x + desktop.width - rect.width)
        val y = rect.y.coerceIn(desktop.y, desktop.y + desktop.height - rect.height)
        return Rectangle(x, y, rect.width, rect.height)
    }

    companion object {
        /** Handle size; the hit area grows with it (see updateShape). */
        private const val HANDLE = 12

        /** Smallest selectable region — a tiny rectangle is never useful to share. */
        private const val MIN_SIZE = 48
    }
}
