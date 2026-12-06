package dev.capitata.aoalink

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameTest {
    @Test
    fun headerMatchesRust() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 0x01020304, byteArrayOf(0xAA.toByte()))
        assertArrayEquals(byteArrayOf(3, 1, 2, 3, 4, 0, 0, 0, 1, 0xAA.toByte()), out.toByteArray())
    }

    @Test
    fun roundTripByteByByte() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 7, "hello".toByteArray())
        Frame.push(out, Frame.NOOP, 0, ByteArray(0))
        Frame.push(out, Frame.END, 7, ByteArray(0))
        val d = Decoder()
        val got = mutableListOf<ReceivedFrame>()
        for (b in out.toByteArray()) {
            d.feed(byteArrayOf(b), 1)
            while (true) got.add(d.next() ?: break)
        }
        assertEquals(2, got.size)
        assertEquals(Frame.DATA, got[0].kind)
        assertEquals("hello", String(got[0].payload))
        assertEquals(Frame.END, got[1].kind)
        assertNull(d.next())
    }

    @Test
    fun padding() {
        for (n in 0 until 300) {
            val out = ByteArrayOutputStream()
            Frame.push(out, Frame.DATA, 1, ByteArray(n))
            Frame.pad(out)
            assertNotEquals(0, out.size() % Frame.PAD_UNIT)
        }
    }

    @Test
    fun largeFeedGrowsBuffer() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 1, ByteArray(200_000) { it.toByte() })
        val bytes = out.toByteArray()
        val d = Decoder()
        d.feed(bytes, bytes.size)
        assertEquals(200_000, d.next()!!.payload.size)
    }

    @Test
    fun hello() {
        val h = Hello(Hello.PROTOCOL_VERSION, "aoa-link-test")
        assertEquals(h, Hello.decode(h.encode()))
        // Same bytes as the Rust side produces.
        assertArrayEquals("AOAL".toByteArray() + byteArrayOf(0, 1, 1) + "a".toByteArray(), Hello(1, "a").encode())
        assertNull(Hello.decode("AOAL".toByteArray() + byteArrayOf(0, 1, 2) + "a".toByteArray()))
    }
}
