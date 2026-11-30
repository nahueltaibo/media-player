package ca.taibo.mediaplayer.cast

import kotlin.test.Test
import kotlin.test.assertEquals

class ByteRangeTest {
    @Test
    fun parsesSingleRanges() {
        assertEquals(ByteRange.Part(0, 99), ByteRange.parse("bytes=0-99", 1_000))
        assertEquals(ByteRange.Part(500, 999), ByteRange.parse("bytes=500-", 1_000))
        assertEquals(ByteRange.Part(900, 999), ByteRange.parse("bytes=-100", 1_000))
        assertEquals(ByteRange.Part(990, 999), ByteRange.parse("bytes=990-5000", 1_000))
        assertEquals(ByteRange.Part(0, 999), ByteRange.parse("bytes=-5000", 1_000))
    }

    @Test
    fun servesTheWholeItemForWhatItWontHandle() {
        assertEquals(ByteRange.Whole, ByteRange.parse(null, 1_000))
        assertEquals(ByteRange.Whole, ByteRange.parse("items=0-1", 1_000))
        assertEquals(ByteRange.Whole, ByteRange.parse("bytes=0-1,5-6", 1_000))
        assertEquals(ByteRange.Whole, ByteRange.parse("bytes=x-y", 1_000))
        assertEquals(ByteRange.Whole, ByteRange.parse("bytes=50-10", 1_000))
    }

    @Test
    fun refusesRangesOutsideTheItem() {
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=1000-", 1_000))
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=-0", 1_000))
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=0-", 0))
    }
}
