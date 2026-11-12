package com.sven.cardesk.widget.host

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WindowFirstFrameWatcher] 的纯逻辑测试。
 *
 * 收到首帧即触发一次成功确认；同一次启动不会重复触发。
 */
class WindowFirstFrameWatcherTest {

    @Test
    fun `首帧回调只触发一次确认`() {
        val watcher = WindowFirstFrameWatcher()
        watcher.begin("pkg", 1)

        assertTrue(watcher.onFirstFrame())
        assertFalse(watcher.onFirstFrame())
        assertFalse(watcher.isWaiting)
    }

    @Test
    fun `目标不匹配时忽略帧回调`() {
        val watcher = WindowFirstFrameWatcher()
        watcher.begin("pkg", 1)

        assertFalse(watcher.matches("other", 1))
        assertFalse(watcher.matches("pkg", 2))
        assertTrue(watcher.matches("pkg", 1))
    }

    @Test
    fun `取消后不再响应帧回调`() {
        val watcher = WindowFirstFrameWatcher()
        watcher.begin("pkg", 1)
        watcher.cancel()

        assertFalse(watcher.matches("pkg", 1))
        assertFalse(watcher.onFirstFrame())
    }
}
