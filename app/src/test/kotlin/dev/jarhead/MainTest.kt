package dev.jarhead

import kotlin.test.Test
import kotlin.test.assertEquals

class MainTest {
    @Test
    fun greetingNamesTheProject() {
        assertEquals("Jarhead", greeting())
    }
}
