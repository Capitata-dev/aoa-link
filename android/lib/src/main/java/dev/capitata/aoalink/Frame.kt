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

    /** Largest amount of unconsumed bytes a [Decoder] holds before giving up. */
    const val MAX_BUFFERED = 2 * (HEADER_LEN + MAX_PAYLOAD)

    fun push(out: ByteArrayOutputStream, kind: Int, stream: UInt, payload: ByteArray, off: Int = 0, len: Int = payload.size) {
        require(kind in NOOP..BYE) { "unknown frame kind: $kind" }
        require(len in 0..MAX_PAYLOAD) { "payload length out of range: $len" }
        require(off >= 0 && off.toLong() + len <= payload.size) { "payload range out of bounds" }
        require(!needsStreamZero(kind) || stream == 0u) { "kind $kind must use stream 0" }
        require(!needsEmptyPayload(kind) || len == 0) { "kind $kind must not carry a payload" }
        val header = ByteBuffer.allocate(HEADER_LEN)
        header.put(kind.toByte()).putInt(stream.toInt()).putInt(len)
        out.write(header.array())
        out.write(payload, off, len)
    }

    fun pad(out: ByteArrayOutputStream) {
        if (out.size() != 0 && out.size() % PAD_UNIT == 0) push(out, NOOP, 0u, ByteArray(0))
    }

    internal fun needsStreamZero(kind: Int) = kind == NOOP || kind == HELLO || kind == HELLO_ACK || kind == BYE

    internal fun needsEmptyPayload(kind: Int) = kind == NOOP || kind == END
}

class FrameException(message: String) : java.io.IOException(message)

class ReceivedFrame(val kind: Int, val stream: UInt, val payload: ByteArray)

/**
 * Collects bytes as they arrive and hands out whole frames, skipping NOOP.
 *
 * After a protocol error the decoder is closed: the byte stream can no longer be
 * trusted to line up with frame boundaries, so [next] and [feed] keep throwing
 * [FrameException] instead of repeating the same error or guessing.
 */
class Decoder {
    private var buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0
    private var failed = false

    fun feed(data: ByteArray, len: Int) {
        if (failed) throw FrameException("the decoder is closed after a protocol error")
        require(len in 0..data.size) { "length out of bounds: $len" }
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
        if (end - start > Frame.MAX_BUFFERED) {
            failed = true
            throw FrameException("frame payload of ${end - start} bytes is too long")
        }
    }

    fun next(): ReceivedFrame? {
        if (failed) throw FrameException("the decoder is closed after a protocol error")
        try {
            return nextInner()
        } catch (e: FrameException) {
            failed = true
            throw e
        }
    }

    private fun nextInner(): ReceivedFrame? {
        while (true) {
            if (end - start < Frame.HEADER_LEN) return null
            val b = ByteBuffer.wrap(buf, start, Frame.HEADER_LEN)
            val kind = b.get().toInt() and 0xFF
            val stream = b.getInt().toUInt()
            val len = b.getInt()
            if (kind > Frame.BYE) throw FrameException("unknown frame kind $kind")
            if (len < 0 || len > Frame.MAX_PAYLOAD) throw FrameException("frame too long: $len")
            if (Frame.needsStreamZero(kind) && stream != 0u) {
                throw FrameException("kind $kind on stream $stream, expected stream 0")
            }
            if (Frame.needsEmptyPayload(kind) && len != 0) {
                throw FrameException("kind $kind must not carry a payload")
            }
            if (end - start < Frame.HEADER_LEN + len) return null
            val payload = buf.copyOfRange(start + Frame.HEADER_LEN, start + Frame.HEADER_LEN + len)
            start += Frame.HEADER_LEN + len
            if (start == end) {
                start = 0
                end = 0
                if (buf.size > 128 * 1024) buf = ByteArray(64 * 1024)
            }
            if (kind == Frame.NOOP) continue
            return ReceivedFrame(kind, stream, payload)
        }
    }
}
