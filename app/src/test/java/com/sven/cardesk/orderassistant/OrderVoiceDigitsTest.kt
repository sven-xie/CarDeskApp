package com.sven.cardesk.orderassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrderVoiceDigitsTest {

    @Test
    fun extractFourDigits_acceptsArabicAndChineseDigits() {
        assertEquals("1234", OrderVoiceDigits.extractFourDigits("1234"))
        assertEquals("1234", OrderVoiceDigits.extractFourDigits("幺二三四"))
        assertEquals("1234", OrderVoiceDigits.extractFourDigits("一二三四"))
    }

    @Test
    fun extractFourDigits_rejectsMoreThanFourDigits() {
        assertNull(OrderVoiceDigits.extractFourDigits("13800138000"))
        assertNull(OrderVoiceDigits.extractFourDigits("后四位1234"))
    }

    @Test
    fun extractTailDigits_acceptsTailKeywordPrefix() {
        assertEquals("1234", OrderVoiceDigits.extractTailDigits("后四位1234"))
        assertEquals("1234", OrderVoiceDigits.extractTailDigits("尾号是1234"))
        assertEquals("5678", OrderVoiceDigits.extractTailDigits("尾号五六七八"))
    }

    @Test
    fun extractTailDigits_returnsNullWhenNoFourDigitRun() {
        assertNull(OrderVoiceDigits.extractTailDigits("没有数字"))
        assertNull(OrderVoiceDigits.extractTailDigits("13800138000"))
    }
}
