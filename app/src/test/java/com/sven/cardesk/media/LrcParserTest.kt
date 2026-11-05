package com.sven.cardesk.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {

    @Test
    fun parsesTimedLyricsAndSorts() {
        val lines = LrcParser.parse(
            """
            [00:12.50]第二句
            [00:10.00]第一句
            [00:15.005]第三句
            """.trimIndent()
        )

        assertEquals(3, lines.size)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals("第一句", lines[0].text)
        assertEquals(12_500L, lines[1].timeMs)
        assertEquals(15_005L, lines[2].timeMs)
        assertTrue(lines.all { it.synced })
    }

    @Test
    fun expandsMultipleTimestampTags() {
        val lines = LrcParser.parse("[00:10.00][01:20.00]重复副歌")

        assertEquals(2, lines.size)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals(80_000L, lines[1].timeMs)
        assertEquals("重复副歌", lines[0].text)
    }

    @Test
    fun fallsBackToPlainLyricsWithProgressTimeline() {
        val lines = LrcParser.parse(
            """
            [ar:测试歌手]
            第一句
            第二句
            """.trimIndent()
        )

        assertEquals(2, lines.size)
        assertEquals(0L, lines[0].timeMs)
        assertEquals(4_000L, lines[1].timeMs)
        assertFalse(lines[0].synced)
        assertFalse(lines[1].synced)
    }
}
