package io.github.daoheyan.btyport.hid

interface MouseSink {
    /** Freeze the owner before a gesture timer can create sender work. */
    fun captureSession(): MouseSink = this
    fun isCurrent(): Boolean = true
    /** Wait for accepted sender work; this confirms local dispatch, not host receipt. */
    suspend fun awaitIdle() {}
    /**
     * Wait after releasing a held pointer button so queued cross-channel input cannot
     * overtake an unacknowledged HID UP report.
     */
    suspend fun awaitRelease() = awaitIdle()
    /** Release only the accepted owner, even if the preferred route has changed. */
    fun releaseSession() { update(0, 0, false, false, 0); pinchEnd() }
    fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int = 0)
    /**
     * High-resolution scroll in Win32 WHEEL_DELTA units (120 = one coarse wheel notch).
     * SPP delivers raw deltas for pixel-smooth scrolling; HID fallback accumulates whole notches.
     */
    fun scrollFine(vDelta: Int, hDelta: Int = 0) {
        val vNotch = vDelta / 120
        val hNotch = hDelta / 120
        if (vNotch != 0 || hNotch != 0) update(0, 0, false, false, vNotch, hNotch)
    }
    fun click(left: Boolean)

    /**
     * 雙指 pinch 手勢的三段事件。begin/update 帶兩指在觸控板上的正規化座標
     * （0..10000，滿版＝整個觸控板 view）——送原始軌跡而非壓成間距，Helper 端
     * 錨在游標做線性映射成 InjectTouchInput 雙接觸點，縮放、邊縮放邊平移、旋轉
     * 都由 host 的手勢辨識忠實解讀（瀏覽器 visual zoom、相片、地圖、OneNote 等）。
     * HID-only 模式不支援，預設為 no-op。
     */
    fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {}
    fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {}
    fun pinchEnd() {}
}

/** Dispatch and owner validation share the sender lock when one is available. */
internal class CapturedMouseSink(
    private val delegate: MouseSink,
    private val dispatch: (() -> Unit) -> Boolean,
) : MouseSink {
    override fun captureSession(): MouseSink = this
    override fun isCurrent() = dispatch { }
    override suspend fun awaitIdle() = delegate.awaitIdle()
    override suspend fun awaitRelease() = delegate.awaitRelease()
    override fun releaseSession() { dispatch { delegate.releaseSession() } }
    override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        dispatch { delegate.update(dx, dy, left, right, wheel, hWheel) }
    }
    override fun scrollFine(vDelta: Int, hDelta: Int) {
        dispatch { delegate.scrollFine(vDelta, hDelta) }
    }
    override fun click(left: Boolean) { dispatch { delegate.click(left) } }
    override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {
        dispatch { delegate.pinchBegin(x0, y0, x1, y1) }
    }
    override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {
        dispatch { delegate.pinchUpdate(x0, y0, x1, y1) }
    }
    override fun pinchEnd() { dispatch { delegate.pinchEnd() } }
}
