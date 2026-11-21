package com.sven.cardesk.widget

/**
 * 窗口卡片宽高比约定（宽度 / 行高）。
 *
 * <p>[WindowBoardView] 用它计算窗口宽度，[com.sven.cardesk.widget.host.WindowDisplayController]
 * 用它反推虚拟屏密度，两处必须使用同一份比例，否则最窄窗口的字号会偏离预期。</p>
 */
object WindowLayoutSpec {
    /** 默认窗口宽高比。 */
    const val DEFAULT_WIDTH_RATIO = 0.45f

    /** 允许拖动到的最窄宽高比。 */
    const val MIN_WIDTH_RATIO = 0.42f

    /** 允许拖动到的最宽宽高比。 */
    const val MAX_WIDTH_RATIO = 0.99f

    /**
     * 窗口高度占窗口板可用高度的比例。
     *
     * <p>用户通过 Dock 的“窗口高度”按钮调节。比例越小，窗口的宽高按同一比例一起缩小，
     * 第一屏可以放下更多窗口；该值会持久化，作为以后所有窗口的默认高度。</p>
     */
    const val MIN_HEIGHT_RATIO = 0.45f
    const val MAX_HEIGHT_RATIO = 1f
    const val DEFAULT_HEIGHT_RATIO = MAX_HEIGHT_RATIO
}
