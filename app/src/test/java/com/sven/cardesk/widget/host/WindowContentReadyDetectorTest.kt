package com.sven.cardesk.widget.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WindowContentReadyDetector] 的纯逻辑测试：首帧判定不依赖 Android 环境，
 * 便于单独验证帧阈值、最短展示时间和重检节流。
 */
class WindowContentReadyDetectorTest {

    @Test
    fun `帧数量不足时不会判定成功`() {
        val detector = WindowContentReadyDetector()
        detector.begin("pkg", 1)

        assertFalse(detector.onFrame(200L) { true })
    }

    @Test
    fun `满足帧数和最短时间后确认可用画面即成功`() {
        val detector = WindowContentReadyDetector()
        detector.begin("pkg", 1)

        assertFalse(detector.onFrame(60L) { true })
        assertTrue(detector.onFrame(150L) { true })
        assertFalse(detector.isWaiting)
    }

    @Test
    fun `空白画面会按重检间隔节流并再次尝试`() {
        val detector = WindowContentReadyDetector()
        detector.begin("pkg", 1)
        var checks = 0

        assertFalse(detector.onFrame(200L) { checks++; false })
        assertFalse(detector.onFrame(210L) { checks++; false })
        assertFalse(detector.onFrame(300L) { checks++; false })
        assertEquals(1, checks)

        assertTrue(detector.onFrame(420L) { checks++; true })
        assertEquals(2, checks)
    }

    @Test
    fun `目标不匹配或已取消时忽略帧回调`() {
        val detector = WindowContentReadyDetector()
        detector.begin("pkg", 1)

        assertFalse(detector.matches("other", 1))
        assertTrue(detector.matches("pkg", 1))

        detector.cancel()
        assertFalse(detector.matches("pkg", 1))
        assertFalse(detector.onFrame(500L) { true })
    }
}
