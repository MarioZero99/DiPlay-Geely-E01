package com.shilapi.xcertplay.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XingruiDayNightSourceTest {
    @Test
    fun parsesEcarxDayNightValues() {
        assertEquals(false, parseEcarxDayNightValue(1))
        assertEquals(true, parseEcarxDayNightValue(2))
        assertNull(parseEcarxDayNightValue(0))
        assertNull(parseEcarxDayNightValue(-1))
        assertNull(parseEcarxDayNightValue(99))
    }
}
