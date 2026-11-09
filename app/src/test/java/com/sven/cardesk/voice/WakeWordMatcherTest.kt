package com.sven.cardesk.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordMatcherTest {

    @Test
    fun matchesPlainWakeWord() {
        val match = WakeWordMatcher.match("你好小伴")
        assertNotNull(match)
        assertEquals("", match!!.tail)
    }

    @Test
    fun matchesWithPunctuationAndSpaces() {
        val match = WakeWordMatcher.match("嗯…你好，小 伴。")
        assertNotNull(match)
        assertEquals("", match!!.tail)
    }

    @Test
    fun matchesCommonHomophones() {
        assertNotNull(WakeWordMatcher.match("您好小伴"))
        assertNotNull(WakeWordMatcher.match("你好小半"))
        assertNotNull(WakeWordMatcher.match("你好小办"))
    }

    @Test
    fun extractsCommandTail() {
        val match = WakeWordMatcher.match("你好小伴，帮我导航")
        assertNotNull(match)
        assertEquals("帮我导航", match!!.tail)
    }

    @Test
    fun matchesCustomWakeWord() {
        val match = WakeWordMatcher.match("小伴同学，打开空调", "小伴同学")
        assertNotNull(match)
        assertEquals("打开空调", match!!.tail)
    }

    @Test
    fun sanitizesCustomWakeWord() {
        assertEquals("你好小伴", WakeWordMatcher.sanitize(" 你好，小伴。 "))
    }

    @Test
    fun ignoresOtherPhrases() {
        assertNull(WakeWordMatcher.match("你好，小班同学"))
        assertNull(WakeWordMatcher.match("小伴小伴"))
        assertNull(WakeWordMatcher.match("打开空调"))
    }
}
