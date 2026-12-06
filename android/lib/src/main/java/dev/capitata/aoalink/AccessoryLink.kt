package dev.capitata.aoalink

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** Something received from the PC. */
sealed class Event {
    data class Data(val stream: Int, val payload: ByteArray) : Event()
    data class End(val stream: Int) : Event()
    data class Bye(val reason: String) : Event()
}

class RejectedException(message: String) : IOException(message)

/**
 * The phone side of a link. Create it from the descriptor returned by
 * `UsbManager.openAccessory`, then call [accept] on a background thread.
 *
 * Reads block, so receive on one thread; [send], [end] and [bye] may be called from
 * another thread (they are synchronized among themselves).
 */
class AccessoryLink(private val fd: ParcelFileDescriptor, private val appId: String) : Closeable {
    private val input = FileInputStream(fd.fileDescriptor)
    private val output = FileOutputStream(fd.fileDescriptor)
    private val decoder = Decoder()

    // Android's accessory driver reads at most 16 KiB per request; a smaller buffer can lose data.
    private val readBuf = ByteArray(16 * 1024)

    init {
        require(Hello.isValidAppId(appId)) { "invalid app id: $appId" }
    }

    /**
     * Waits for the PC's HELLO. Answers HELLO_ACK if it names this app and protocol version,
     * otherwise BYE, and throws [RejectedException].
     */
    fun accept(): Hello {
        val f = nextFrame()
        if (f.kind != Frame.HELLO) {
            bye("expected HELLO")
            throw RejectedException("expected HELLO, got kind ${f.kind}")
        }
        val hello = Hello.decode(f.payload)
        if (hello == null || hello.app != appId || hello.protocol != Hello.PROTOCOL_VERSION) {
            bye("app or version does not match")
            throw RejectedException("PC introduced itself as ${hello?.app} v${hello?.protocol}")
        }
        write { Frame.push(it, Frame.HELLO_ACK, 0, Hello(Hello.PROTOCOL_VERSION, appId).encode()) }
        return hello
    }

    /** Blocks until the next event. Throws [IOException] when the cable is pulled or the link closes. */
    fun receive(): Event {
        val f = nextFrame()
        return when (f.kind) {
            Frame.DATA -> Event.Data(f.stream, f.payload)
            Frame.END -> Event.End(f.stream)
            Frame.BYE -> Event.Bye(String(f.payload, Charsets.UTF_8))
            else -> throw FrameException("unexpected frame kind ${f.kind}")
        }
    }

    /** Sends data on a stream; large data is split into several frames. */
    fun send(stream: Int, data: ByteArray) {
        var off = 0
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            val start = off
            write { Frame.push(it, Frame.DATA, stream, data, start, n) }
            off += n
        }
    }

    fun end(stream: Int) = write { Frame.push(it, Frame.END, stream, ByteArray(0)) }

    fun bye(reason: String) = write { Frame.push(it, Frame.BYE, 0, reason.toByteArray(Charsets.UTF_8)) }

    override fun close() {
        try { input.close() } catch (_: IOException) {}
        try { output.close() } catch (_: IOException) {}
        fd.close()
    }

    private fun nextFrame(): ReceivedFrame {
        while (true) {
            decoder.next()?.let { return it }
            val n = input.read(readBuf)
            if (n < 0) throw IOException("link closed")
            decoder.feed(readBuf, n)
        }
    }

    @Synchronized
    private fun write(build: (ByteArrayOutputStream) -> Unit) {
        val out = ByteArrayOutputStream()
        build(out)
        Frame.pad(out)
        output.write(out.toByteArray())
        output.flush()
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
