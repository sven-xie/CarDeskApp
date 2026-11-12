package com.sven.cardesk.widget.host

/**
 * 记录某次启动是否已经收到 TextureView 的首帧回调。
 *
 * <p>收到首帧即认为窗口已经有画面、应用已经成功打开；
 * 本类只负责做“一次启动只触发一次”的目标匹配。</p>
 */
class WindowFirstFrameWatcher {

    private var waiting = false
    private var packageName: String? = null
    private var displayId = -1

    val isWaiting: Boolean
        get() = waiting

    /** 一次启动 / 一次虚拟屏重建对应一次 begin。 */
    fun begin(packageName: String, displayId: Int) {
        this.packageName = packageName
        this.displayId = displayId
        waiting = true
    }

    /** 当前帧回调是否属于正在等待的目标窗口。 */
    fun matches(packageName: String?, displayId: Int): Boolean =
        waiting && this.packageName == packageName && this.displayId == displayId

    /** 标记首帧已到达；同一次 begin 只会返回一次 true。 */
    fun onFirstFrame(): Boolean {
        if (!waiting) return false
        waiting = false
        return true
    }

    fun cancel() {
        waiting = false
        packageName = null
        displayId = -1
    }
}
