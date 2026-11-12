package com.sven.cardesk.widget.host

/**
 * 基于 `TextureView.onSurfaceTextureUpdated` 的“画面已打开”判定器。
 *
 * <p>虚拟屏内容真正开始合成时，TextureView 会持续收到帧回调。仅凭
 * `startActivity` 返回不足以说明应用已经画出画面，因此这里以帧回调作为
 * 主判定信号：</p>
 *
 * <ul>
 *   <li>至少收到 [minFrameUpdates] 次帧更新，过滤一次性瞬时帧；</li>
 *   <li>距离加载态出现至少 [minElapsedMs]，避免加载动画一闪而过；</li>
 *   <li>按 [recheckIntervalMs] 节流做一次“帧是否可用”的确认；</li>
 *   <li>GL 渲染路径下由渲染器判断是否仍是黑屏，直接 Surface 路径下采样一次
 *       位图确认不是黑屏。</li>
 * </ul>
 */
class WindowContentReadyDetector(
    private val minFrameUpdates: Int = MIN_FRAME_UPDATES,
    private val minElapsedMs: Long = MIN_ELAPSED_MS,
    private val recheckIntervalMs: Long = RECHECK_INTERVAL_MS,
) {

    private var enabled = false
    private var satisfied = false
    private var packageName: String? = null
    private var displayId = -1
    private var frameUpdates = 0
    private var lastCheckElapsedMs = 0L

    val isWaiting: Boolean
        get() = enabled

    /** 一次启动 / 一次虚拟屏重建对应一次 begin，后续帧回调必须与目标匹配。 */
    fun begin(packageName: String, displayId: Int) {
        this.packageName = packageName
        this.displayId = displayId
        enabled = true
        satisfied = false
        frameUpdates = 0
        lastCheckElapsedMs = 0L
    }

    /** 当前帧回调是否属于正在等待的目标窗口。 */
    fun matches(packageName: String?, displayId: Int): Boolean =
        enabled && this.packageName == packageName && this.displayId == displayId

    /**
     * 处理一次帧回调。
     *
     * @param elapsedMs 从加载态出现到现在的耗时。
     * @param isFrameUsable 对当前帧做一次内容确认（黑屏 / 空白检测）。
     * @return true 表示已经确认画面打开，调用方应隐藏加载态。
     */
    fun onFrame(elapsedMs: Long, isFrameUsable: () -> Boolean): Boolean {
        if (!enabled || satisfied) return false
        frameUpdates++
        if (frameUpdates < minFrameUpdates) return false
        if (elapsedMs < minElapsedMs) return false
        if (lastCheckElapsedMs > 0 && elapsedMs - lastCheckElapsedMs < recheckIntervalMs) {
            return false
        }
        lastCheckElapsedMs = elapsedMs
        if (!isFrameUsable()) return false
        satisfied = true
        enabled = false
        return true
    }

    fun cancel() {
        enabled = false
        satisfied = false
        packageName = null
        displayId = -1
        frameUpdates = 0
        lastCheckElapsedMs = 0L
    }

    private companion object {
        const val MIN_FRAME_UPDATES = 2
        const val MIN_ELAPSED_MS = 120L
        const val RECHECK_INTERVAL_MS = 200L
    }
}
