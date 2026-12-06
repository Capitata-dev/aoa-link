package dev.capitata.aoalink

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameTest {
    @Test
    fun headerMatchesRust() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 0x01020304u, byteArrayOf(0xAA.toByte()))
        assertArrayEquals(byteArrayOf(3, 1, 2, 3, 4, 0, 0, 0, 1, 0xAA.toByte()), out.toByteArray())
    }

    @Test
    fun roundTripByteByByte() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 7u, "hello".toByteArray())
        Frame.push(out, Frame.NOOP, 0u, ByteArray(0))
        Frame.push(out, Frame.END, 7u, ByteArray(0))
        val d = Decoder()
        val got = mutableListOf<ReceivedFrame>()
        for (b in out.toByteArray()) {
            d.feed(byteArrayOf(b), 1)
            while (true) got.add(d.next() ?: break)
        }
        assertEquals(2, got.size)
        assertEquals(Frame.DATA, got[0].kind)
        assertEquals(7u, got[0].stream)
        assertEquals("hello", String(got[0].payload))
        assertEquals(Frame.END, got[1].kind)
        assertNull(d.next())
    }

    @Test
    fun padding() {
        for (n in 0 until 300) {
            val out = ByteArrayOutputStream()
            Frame.push(out, Frame.DATA, 1u, ByteArray(n))
            Frame.pad(out)
            assertNotEquals(0, out.size() % Frame.PAD_UNIT)
        }
        val empty = ByteArrayOutputStream()
        Frame.pad(empty)
        assertEquals(0, empty.size())
    }

    @Test
    fun largeFeedGrowsBuffer() {
        val out = ByteArrayOutputStream()
        Frame.push(out, Frame.DATA, 1u, ByteArray(200_000) { it.toByte() })
        val bytes = out.toByteArray()
        val d = Decoder()
        d.feed(bytes, bytes.size)
        assertEquals(200_000, d.next()!!.payload.size)
    }

    @Test
    fun rejectsStreamAndPayloadViolations() {
        // NOOP on stream 7.
        val d1 = Decoder()
        d1.feed(byteArrayOf(0, 0, 0, 0, 7, 0, 0, 0, 0), 9)
        assertThrows(FrameException::class.java) { d1.next() }
        // After an error the decoder stays closed instead of repeating it.
        assertThrows(FrameException::class.java) { d1.next() }
        assertThrows(FrameException::class.java) { d1.feed(byteArrayOf(0), 1) }

        // END with a payload.
        val d2 = Decoder()
        d2.feed(byteArrayOf(4, 0, 0, 0, 1, 0, 0, 0, 1, 0xAA.toByte()), 10)
        assertThrows(FrameException::class.java) { d2.next() }

        // Unknown kind.
        val d3 = Decoder()
        d3.feed(byteArrayOf(9, 0, 0, 0, 0, 0, 0, 0, 0), 9)
        assertThrows(FrameException::class.java) { d3.next() }

        // The sender side refuses to build such frames too.
        assertThrows(IllegalArgumentException::class.java) {
            Frame.push(ByteArrayOutputStream(), Frame.BYE, 3u, ByteArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Frame.push(ByteArrayOutputStream(), Frame.END, 1u, byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Frame.push(ByteArrayOutputStream(), 200, 0u, ByteArray(0))
        }
    }

    @Test
    fun feedIsBounded() {
        val d = Decoder()
        // A header announcing a full-size frame that never completes.
        d.feed(byteArrayOf(3, 0, 0, 0, 1, 0, 0x10, 0, 0), 9)
        val chunk = ByteArray(64 * 1024)
        assertThrows(FrameException::class.java) {
            repeat(64) { d.feed(chunk, chunk.size) }
        }
    }

    @Test
    fun hello() {
        val h = Hello(Hello.PROTOCOL_VERSION, "aoa-link-test")
        assertEquals(h, Hello.decode(h.encode()))
        // Same bytes as the Rust side produces.
        assertArrayEquals("AOAL".toByteArray() + byteArrayOf(0, 1, 1) + "a".toByteArray(), Hello(1, "a").encode())
        assertNull(Hello.decode("AOAL".toByteArray() + byteArrayOf(0, 1, 2) + "a".toByteArray()))
        assertThrows(IllegalArgumentException::class.java) { Hello(1, "a".repeat(300)) }
    }
}
