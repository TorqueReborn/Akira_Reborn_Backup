package com.ghostreborn.akira

import com.ghostreborn.akira.features.player.services.StreamParser
import org.junit.Assert.assertEquals
import org.junit.Test

class MkissaStreamUrlDecoderTest {
    private val keys = listOf(
        "allanimenews",
        "1234567890123456789",
        "1234567890123456789012345",
        "s5feqxw21",
        "feqx1"
    )

    private val prefixes = listOf("#", "##", "#-", "--", "-#")

    @Test
    fun decodesEveryExplicitMkissaKeySelector() {
        val expected = "https://cdn.example.test/video/master.m3u8"

        keys.indices.forEach { keyIndex ->
            val mask = keys[keyIndex].fold(0) { value, character -> value xor character.code }
            val encoded = prefixes[keyIndex] + expected.toByteArray(Charsets.UTF_8)
                .joinToString("") { byte -> "%02x".format((byte.toInt() and 0xFF) xor mask) }

            assertEquals("Failed key selector $keyIndex", expected, StreamParser.decodeMkissaSource(encoded))
        }
    }

    @Test
    fun decodesRelativeInternalClockPaths() {
        val expected = "/apivtwo/clock?token=abc123"
        val keyIndex = 3
        val mask = keys[keyIndex].fold(0) { value, character -> value xor character.code }
        val encoded = prefixes[keyIndex] + expected.toByteArray(Charsets.UTF_8)
            .joinToString("") { byte -> "%02x".format((byte.toInt() and 0xFF) xor mask) }

        assertEquals(expected, StreamParser.decodeMkissaSource(encoded))
    }

    @Test
    fun leavesUnencodedUrlsForTheNormalParserPath() {
        assertEquals(null, StreamParser.decodeMkissaSource("https://cdn.example.test/video.m3u8"))
    }
}
