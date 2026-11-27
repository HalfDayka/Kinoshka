package hd.kinoshka.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.W32APIOptions

internal object Win32 {
    /**
     * HWND heavyweight-канваса AWT внутри окна с заданным заголовком.
     * mpv через опцию wid рендерит прямо в это дочернее окно.
     * AWT-пир канваса на Windows регистрирует класс "SunAwtCanvas".
     */
    fun findChildCanvasHwnd(windowTitle: String): Long? {
        val parent: HWND = User32.INSTANCE.FindWindow(null, windowTitle) ?: return null
        val found = arrayOfNulls<HWND>(1)
        val proc = object : WinUser.WNDENUMPROC {
            override fun callback(child: HWND, data: Pointer?): Boolean {
                val className = CharArray(64)
                User32.INSTANCE.GetClassName(child, className, 64)
                if (String(className).trim('\u0000') == "SunAwtCanvas") {
                    found[0] = child
                    return false
                }
                return true
            }
        }
        User32.INSTANCE.EnumChildWindows(parent, proc, null)
        return found[0]?.let { Pointer.nativeValue(it.pointer) }
    }

    /** HWND окна верхнего уровня по точному заголовку (точки входа плеера и окна видео). */
    fun findWindowHwnd(title: String): Long? {
        val hwnd: HWND = User32.INSTANCE.FindWindow(null, title) ?: return null
        return Pointer.nativeValue(hwnd.pointer)
    }

    private fun hwndOf(peer: Long): HWND = HWND(Pointer.createConstant(peer))

    /** Поставить hwnd непосредственно ПОД insertBelowHwnd по z-порядку (видео под окном UI). */
    fun setZOrderBelow(hwnd: Long, insertBelowHwnd: Long) {
        User32.INSTANCE.SetWindowPos(
            hwndOf(hwnd),
            hwndOf(insertBelowHwnd),
            0, 0, 0, 0,
            WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or WinUser.SWP_NOACTIVATE,
        )
    }

    /** Геометрия окна без активации (синхронизация окна видео с окном плеера). */
    fun moveWindow(hwnd: Long, x: Int, y: Int, width: Int, height: Int) {
        User32.INSTANCE.SetWindowPos(
            hwndOf(hwnd),
            null,
            x, y, width, height,
            WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE,
        )
    }

    /** Клиентская область окна в экранных координатах (без рамки/заголовка). */
    fun clientRectOnScreen(hwnd: Long): java.awt.Rectangle? {
        val info = com.sun.jna.platform.win32.WinUser.WINDOWINFO().apply { cbSize = size() }
        if (!User32.INSTANCE.GetWindowInfo(hwndOf(hwnd), info)) return null
        val r = info.rcClient
        return java.awt.Rectangle(r.left, r.top, r.right - r.left, r.bottom - r.top)
    }

    fun isWindowVisible(hwnd: Long): Boolean =
        User32.INSTANCE.IsWindowVisible(hwndOf(hwnd))

    fun isMinimized(hwnd: Long): Boolean {
        val placement = com.sun.jna.platform.win32.WinUser.WINDOWPLACEMENT().apply {
            length = size()
        }
        if (!User32.INSTANCE.GetWindowPlacement(hwndOf(hwnd), placement).booleanValue()) return false
        return placement.showCmd == com.sun.jna.platform.win32.WinUser.SW_SHOWMINIMIZED
    }

    fun hideWindow(hwnd: Long) {
        User32.INSTANCE.ShowWindow(hwndOf(hwnd), WinUser.SW_HIDE)
    }

    fun showWindowNoActivate(hwnd: Long) {
        User32.INSTANCE.ShowWindow(hwndOf(hwnd), WinUser.SW_SHOWNOACTIVATE)
    }

    // --- Borderless fullscreen (Windows) ---
    // AWT/Compose fullscreen is a platform peer operation and can leave the
    // taskbar or a maximized frame behind. On Windows we strip the frame via
    // WS_OVERLAPPEDWINDOW and cover the monitor rect with a topmost window.

    private data class SavedWindow(
        val style: Int,
        val exStyle: Int,
        val bounds: java.awt.Rectangle,
        val maximized: Boolean,
    )

    private val hwndTopmost: HWND = HWND(Pointer.createConstant(-1))
    private val hwndNotTopmost: HWND = HWND(Pointer.createConstant(-2))

    private var savedWindow: SavedWindow? = null

    fun isFullscreenNative(): Boolean = savedWindow != null

    fun enterBorderlessFullscreen(
        hwnd: Long,
        bounds: java.awt.Rectangle,
        maximized: Boolean,
    ): Boolean {
        val h = hwndOf(hwnd)
        if (savedWindow != null) return true
        val style = User32.INSTANCE.GetWindowLong(h, WinUser.GWL_STYLE)
        val exStyle = User32.INSTANCE.GetWindowLong(h, WinUser.GWL_EXSTYLE)
        savedWindow = SavedWindow(style, exStyle, java.awt.Rectangle(bounds), maximized)

        // A maximized window keeps WS_MAXIMIZE; restore before stripping.
        if (maximized) {
            User32.INSTANCE.ShowWindow(h, WinUser.SW_RESTORE)
        }
        User32.INSTANCE.SetWindowLong(
            h,
            WinUser.GWL_STYLE,
            style and WinUser.WS_OVERLAPPEDWINDOW.inv() and WinUser.WS_MAXIMIZE.inv(),
        )
        User32.INSTANCE.SetWindowLong(h, WinUser.GWL_EXSTYLE, exStyle)
        User32.INSTANCE.SetWindowPos(
            h,
            hwndTopmost,
            bounds.x,
            bounds.y,
            bounds.width,
            bounds.height,
            WinUser.SWP_FRAMECHANGED or WinUser.SWP_SHOWWINDOW or WinUser.SWP_NOOWNERZORDER,
        )
        return true
    }

    fun exitBorderlessFullscreen(hwnd: Long): Boolean {
        val saved = savedWindow ?: return false
        savedWindow = null
        val h = hwndOf(hwnd)
        User32.INSTANCE.SetWindowLong(h, WinUser.GWL_STYLE, saved.style)
        User32.INSTANCE.SetWindowLong(h, WinUser.GWL_EXSTYLE, saved.exStyle)
        if (saved.maximized) {
            User32.INSTANCE.ShowWindow(h, WinUser.SW_MAXIMIZE)
        } else {
            User32.INSTANCE.ShowWindow(h, WinUser.SW_RESTORE)
            User32.INSTANCE.SetWindowPos(
                h,
                hwndNotTopmost,
                saved.bounds.x,
                saved.bounds.y,
                saved.bounds.width,
                saved.bounds.height,
                WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOOWNERZORDER,
            )
        }
        User32.INSTANCE.SetWindowPos(
            h,
            hwndNotTopmost,
            0, 0, 0, 0,
            WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or
                WinUser.SWP_NOOWNERZORDER or WinUser.SWP_FRAMECHANGED,
        )
        return true
    }

    // --- native window move + video sync -------------------------------------
    private const val WM_NCLBUTTONDOWN = 0x00A1
    private const val HTCAPTION = 2

    private interface User32Extra : Library {
        fun ReleaseCapture(): Boolean
    }

    private interface User32Send : Library {
        fun SendMessage(hWnd: HWND, msg: Int, wParam: WinDef.WPARAM, lParam: WinDef.LPARAM): WinDef.LRESULT
    }

    private interface Gdi32Region : Library {
        fun CreateRoundRectRgn(x1: Int, y1: Int, x2: Int, y2: Int, w: Int, h: Int): Pointer
        fun DeleteObject(obj: Pointer): Boolean
    }

    private interface User32Region : Library {
        fun SetWindowRgn(hWnd: HWND, hRgn: Pointer?, bRedraw: Boolean): Int
    }

    private val user32Extra: User32Extra? by lazy {
        runCatching {
            Native.load("user32", User32Extra::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }.getOrNull()
    }
    private val user32Send: User32Send? by lazy {
        runCatching {
            // SendMessage is a macro over SendMessageW; DEFAULT_OPTIONS maps the
            // name to the Unicode export. Plain Native.load looks for the
            // non-existent "SendMessage" symbol.
            Native.load("user32", User32Send::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }.getOrNull()
    }
    private val gdi32Rgn: Gdi32Region? by lazy {
        runCatching { Native.load("gdi32", Gdi32Region::class.java) }.getOrNull()
    }
    private val user32Rgn: User32Region? by lazy {
        runCatching { Native.load("user32", User32Region::class.java) }.getOrNull()
    }

    /** Outer window rect (physical pixels). */
    fun windowRect(hwnd: Long): java.awt.Rectangle? {
        val r = WinDef.RECT()
        if (!User32.INSTANCE.GetWindowRect(hwndOf(hwnd), r)) return null
        return java.awt.Rectangle(r.left, r.top, r.right - r.left, r.bottom - r.top)
    }

    /** Moves the window without changing its size. */
    fun moveWindowTo(hwnd: Long, x: Int, y: Int): Boolean {
        val rect = windowRect(hwnd) ?: return false
        moveWindow(hwnd, x, y, rect.width, rect.height)
        return true
    }

    /** Starts the native Windows move loop (smooth, Aero Snap, multi-monitor). */
    fun startWindowDrag(title: String): Boolean {
        val hwnd = findWindowHwnd(title) ?: return false
        return startWindowDrag(hwnd)
    }

    /** Starts the native Windows move loop (smooth, Aero Snap, multi-monitor). */
    fun startWindowDrag(hwnd: Long): Boolean {
        val h = hwndOf(hwnd)
        val point = WinDef.POINT()
        User32.INSTANCE.GetCursorPos(point)
        val lParam = WinDef.LPARAM(
            ((point.y.toLong() and 0xFFFFL) shl 16) or (point.x.toLong() and 0xFFFFL)
        )
        return runCatching {
            // The move loop only starts for the foreground window. A real click
            // already activates it, but a synthetic/parented click may not.
            User32.INSTANCE.SetForegroundWindow(h)
            user32Extra?.ReleaseCapture()
            user32Send?.SendMessage(
                h,
                WM_NCLBUTTONDOWN,
                WinDef.WPARAM(HTCAPTION.toLong()),
                lParam,
            ) != null
        }.getOrDefault(false)
    }

    /** Moves the video window to the player's client rect and rounds its corners. */
    fun syncVideoWindow(playerHwnd: Long, videoHwnd: Long, cornerRadiusPx: Int = 0): Boolean {
        if (!isWindowVisible(playerHwnd) || isMinimized(playerHwnd)) {
            hideWindow(videoHwnd)
            return true
        }
        if (!isWindowVisible(videoHwnd)) showWindowNoActivate(videoHwnd)
        val rect = clientRectOnScreen(playerHwnd) ?: return false
        moveWindow(videoHwnd, rect.x, rect.y, rect.width, rect.height)
        applyWindowRegion(videoHwnd, rect.width, rect.height, cornerRadiusPx)
        setZOrderBelow(videoHwnd, playerHwnd)
        return true
    }

    fun syncVideoWindow(
        playerTitle: String,
        videoTitle: String,
        cornerRadiusPx: Int = 0,
    ): Boolean {
        val playerHwnd = findWindowHwnd(playerTitle) ?: return false
        val videoHwnd = findWindowHwnd(videoTitle) ?: return false
        return syncVideoWindow(playerHwnd, videoHwnd, cornerRadiusPx)
    }

    private data class WindowRegionKey(
        val hwnd: Long,
        val width: Int,
        val height: Int,
        val radius: Int,
    )

    @Volatile
    private var lastWindowRegion: WindowRegionKey? = null

    /** Rounded window region (hard clip) with a short cache: resize recreates it. */
    private fun applyWindowRegion(hwnd: Long, width: Int, height: Int, radiusPx: Int) {
        val key = WindowRegionKey(hwnd, width, height, radiusPx)
        if (key == lastWindowRegion) return
        val user32 = user32Rgn ?: return
        if (radiusPx <= 0) {
            user32.SetWindowRgn(hwndOf(hwnd), null, true)
            lastWindowRegion = key
            return
        }
        val gdi32 = gdi32Rgn ?: return
        val region = gdi32.CreateRoundRectRgn(
            0, 0, width + 1, height + 1, radiusPx * 2, radiusPx * 2,
        ) ?: return
        if (user32.SetWindowRgn(hwndOf(hwnd), region, true) == 0) {
            gdi32.DeleteObject(region)
        } else {
            lastWindowRegion = key
        }
    }
}
