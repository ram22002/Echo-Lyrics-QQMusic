package dev.brahmkshatriya.echo.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QqParseTest {

    @Test
    fun parsesQrcWordTiming() {
        val qrc = "[18940,3660](18940,270,0)We're (19210,180,0)no (19390,600,0)strangers\n[22600,2000]Line two"
        val lines = parseQrc(qrc)
        assertEquals(2, lines.size)
        assertEquals("We're no strangers", lines[0].text)
        assertEquals(3, lines[0].words.size)
    }

    @Test
    fun codecDecodesHexAndBase64() {
        assertEquals("AB", String(Codec.hex("4142"), Charsets.UTF_8))
        assertEquals("hello", String(Codec.base64("aGVsbG8="), Charsets.UTF_8))
        assertTrue(parseQrc("").isEmpty())
    }
}
