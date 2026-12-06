package dev.capitata.aoalink

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Frames carried over the accessory's bulk endpoints. Same layout as the Rust crate:
 * `kind (1) | stream (4, big-endian) | length (4, big-endian) | payload`.
 */
object Frame {
    const val HEADER_LEN = 9
    const val MAX_PAYLOAD = 1 shl 20

    /** A write whose length is a multiple of this gets a NOOP frame added (see the Rust docs). */
    const val PAD_UNIT = 64

    const val NOOP = 0
    const val HELLO = 1
    const val HELLO_ACK = 2
    const val DATA = 3
    const val END = 4
    const val BYE = 5

    fun push(out: ByteArrayOutputStream, kind: Int, stream: Int, payload: ByteArray, off: Int = 0, len: Int = payload.size) {
        require(len <= MAX_PAYLOAD) { "payload too long: $len" }
        val header = ByteBuffer.allocate(HEADER_LEN)
        header.put(kind.toByte()).putInt(stream).putInt(len)
        out.write(header.array())
        out.write(payload, off, len)
    }

    fun pad(out: ByteArrayOutputStream) {
        if (out.size() % PAD_UNIT == 0) push(out, NOOP, 0, ByteArray(0))
    }
}

class FrameException(message: String) : java.io.IOException(message)

class ReceivedFrame(val kind: Int, val stream: Int, val payload: ByteArray)

/** Collects bytes as they arrive and hands out whole frames, skipping NOOP. */
class Decoder {
    private var buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    fun feed(data: ByteArray, len: Int) {
        if (end + len > buf.size) {
            val used = end - start
            val bigger = if (used + len > buf.size) ByteArray(maxOf(buf.size * 2, used + len)) else buf
            System.arraycopy(buf, start, bigger, 0, used)
            buf = bigger
            start = 0
            end = used
        }
        System.arraycopy(data, 0, buf, end, len)
        end += len
    }

    fun next(): ReceivedFrame? {
        while (true) {
            if (end - start < Frame.HEADER_LEN) return null
            val b = ByteBuffer.wrap(buf, start, Frame.HEADER_LEN)
            val kind = b.get().toInt() and 0xFF
            val stream = b.getInt()
            val len = b.getInt()
            if (kind > Frame.BYE) throw FrameException("unknown frame kind $kind")
            if (len < 0 || len > Frame.MAX_PAYLOAD) throw FrameException("frame too long: $len")
            if (end - start < Frame.HEADER_LEN + len) return null
            val payload = buf.copyOfRange(start + Frame.HEADER_LEN, start + Frame.HEADER_LEN + len)
            start += Frame.HEADER_LEN + len
            if (start == end) {
                start = 0
                end = 0
            }
            if (kind == Frame.NOOP) continue
            return ReceivedFrame(kind, stream, payload)
        }
    }
}
