package dev.capitata.aoalink

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Something received from the PC. */
sealed class Event {
    class Data(val stream: UInt, val payload: ByteArray) : Event() {
        override fun equals(other: Any?): Boolean =
            other is Data && stream == other.stream && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * stream.hashCode() + payload.contentHashCode()

        override fun toString(): String = "Data(stream=$stream, payload=${payload.size} bytes)"
    }

    data class End(val stream: UInt) : Event()
    data class Bye(val reason: String) : Event()
}

class RejectedException(message: String) : IOException(message)

/**
 * The phone side of a link. Create it from the descriptor returned by
 * `UsbManager.openAccessory` (the link takes ownership of it), then call
 * [accept] on a background thread.
 *
 * A reader thread moves frames into a bounded queue, so [accept] and [receive]
 * can wait with a timeout and [close] ends a blocked wait at once. [send],
 * [end] and [bye] may be called from another thread; sends are serialized, so
 * chunks of one send never mix with another send's chunks.
 *
 * The handshake state is enforced: [receive] before [accept] and a second
 * [accept] throw [IllegalStateException]. After BYE or a protocol error the
 * link is closed and further calls throw [IOException].
 */
class AccessoryLink(fd: ParcelFileDescriptor, private val appId: String) : Closeable {
    private enum class State { NEW, ACCEPTED, CLOSED }

    private val output = ParcelFileDescriptor.AutoCloseOutputStream(fd)
    private val input: ParcelFileDescriptor.AutoCloseInputStream
    private val frames = ArrayBlockingQueue<ReceivedFrame>(64)
    private val closedFlag = AtomicBoolean(false)
    private val acceptStarted = AtomicBoolean(false)

    @Volatile
    private var state = State.NEW

    @Volatile
    private var failure: IOException? = null

    private val reader: Thread

    init {
        require(Hello.isValidAppId(appId)) { "invalid app id: $appId" }
        // The reader gets its own descriptor so closing it never disturbs the
        // writer's, and each descriptor is closed exactly once by its stream.
        val readerFd = try {
            fd.dup()
        } catch (e: IOException) {
            try { output.close() } catch (_: IOException) {}
            throw e
        }
        input = ParcelFileDescriptor.AutoCloseInputStream(readerFd)
        reader = Thread({ readLoop() }, "aoa-link-reader").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Waits for the PC's HELLO, at most [timeoutMillis] (the protocol allows a
     * minute, which can include a permission dialog). Answers HELLO_ACK if it
     * names this app and protocol version, otherwise BYE, and throws
     * [RejectedException]. On timeout the link is closed and
     * [SocketTimeoutException] is thrown.
     */
    fun accept(timeoutMillis: Long = 60_000): Hello {
        if (!acceptStarted.compareAndSet(false, true)) {
            throw IllegalStateException("accept() called twice")
        }
        val f = try {
            nextFrame(timeoutMillis)
        } catch (e: IOException) {
            // A timeout, a pulled cable or a garbled first frame: the link is not usable.
            close()
            throw e
        }
        if (f.kind != Frame.HELLO) {
            sendBye("expected HELLO")
            close()
            throw RejectedException("expected HELLO, got kind ${f.kind}")
        }
        val hello = Hello.decode(f.payload)
        if (hello == null || hello.app != appId || hello.protocol != Hello.PROTOCOL_VERSION) {
            sendBye("app or version does not match")
            close()
            throw RejectedException("PC introduced itself as ${hello?.app} v${hello?.protocol}")
        }
        write { Frame.push(it, Frame.HELLO_ACK, 0u, Hello(Hello.PROTOCOL_VERSION, appId).encode()) }
        state = State.ACCEPTED
        return hello
    }

    /** Blocks until the next event. Throws [IOException] when the cable is pulled or the link closes. */
    fun receive(): Event = receive(-1)

    /**
     * Waits up to [timeoutMillis] for the next event. Throws
     * [SocketTimeoutException] if nothing arrives in time; the link stays open.
     * A negative timeout waits without a deadline.
     */
    fun receive(timeoutMillis: Long): Event {
        when (state) {
            State.NEW -> throw IllegalStateException("receive() before accept()")
            State.CLOSED -> throw IOException("link closed")
            State.ACCEPTED -> {}
        }
        val f = nextFrame(if (timeoutMillis < 0) null else timeoutMillis)
        return when (f.kind) {
            Frame.DATA -> Event.Data(f.stream, f.payload)
            Frame.END -> Event.End(f.stream)
            Frame.BYE -> {
                state = State.CLOSED
                Event.Bye(String(f.payload, Charsets.UTF_8))
            }
            else -> {
                close()
                throw FrameException("unexpected frame kind ${f.kind}")
            }
        }
    }

    /** Sends data on a stream; large data is split into several frames. Empty data is one empty frame. */
    @Synchronized
    fun send(stream: UInt, data: ByteArray) {
        checkAccepted()
        if (data.isEmpty()) {
            write { Frame.push(it, Frame.DATA, stream, data) }
            return
        }
        var off = 0
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            val start = off
            write { Frame.push(it, Frame.DATA, stream, data, start, n) }
            off += n
        }
    }

    @Synchronized
    fun end(stream: UInt) {
        checkAccepted()
        write { Frame.push(it, Frame.END, stream, ByteArray(0)) }
    }

    /** Tells the PC the link is closing. The link is closed afterwards. */
    @Synchronized
    fun bye(reason: String) {
        if (state == State.CLOSED) throw IOException("link closed")
        try {
            sendBye(reason)
        } finally {
            state = State.CLOSED
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        state = State.CLOSED
        try { output.close() } catch (_: IOException) {}
        try { input.close() } catch (_: IOException) {}
    }

    private fun checkAccepted() {
        when (state) {
            State.NEW -> throw IllegalStateException("send() before accept()")
            State.CLOSED -> throw IOException("link closed")
            State.ACCEPTED -> {}
        }
    }

    private fun sendBye(reason: String) {
        write { Frame.push(it, Frame.BYE, 0u, reason.toByteArray(Charsets.UTF_8)) }
    }

    private fun nextFrame(timeoutMillis: Long?): ReceivedFrame {
        val deadline = if (timeoutMillis == null || timeoutMillis > Long.MAX_VALUE / 2_000_000) {
            Long.MAX_VALUE
        } else {
            require(timeoutMillis >= 0) { "timeout must not be negative" }
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        }
        while (true) {
            val remainingMs = if (deadline == Long.MAX_VALUE) {
                50L
            } else {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) throw SocketTimeoutException("timed out waiting for a frame")
                minOf(left, 50L)
            }
            val frame = frames.poll(remainingMs, TimeUnit.MILLISECONDS)
            if (frame != null) return frame
            val f = failure
            if (f != null) {
                frames.poll()?.let { return it }
                state = State.CLOSED
                throw f
            }
            if (closedFlag.get()) throw IOException("link closed")
        }
    }

    private fun readLoop() {
        val decoder = Decoder()
        // Android's accessory driver reads at most 16 KiB per request; a smaller buffer can lose data.
        val readBuf = ByteArray(16 * 1024)
        try {
            while (!closedFlag.get()) {
                val n = input.read(readBuf)
                if (n < 0) throw IOException("link closed")
                decoder.feed(readBuf, n)
                while (true) {
                    val frame = decoder.next() ?: break
                    // Bounded queue: a full queue holds the reader here, which
                    // pushes back on the USB endpoint instead of growing memory.
                    while (!frames.offer(frame, 100, TimeUnit.MILLISECONDS)) {
                        if (closedFlag.get()) return
                    }
                }
            }
        } catch (e: IOException) {
            if (!closedFlag.get()) failure = e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!closedFlag.get()) failure = java.io.InterruptedIOException("reader interrupted")
        } catch (e: Throwable) {
            // Anything else (for example OutOfMemoryError) ends the reader thread. Record it,
            // so a waiting accept() or receive() throws instead of waiting forever.
            if (!closedFlag.get()) failure = IOException("reader stopped: $e", e)
        }
    }

    @Synchronized
    private fun write(build: (ByteArrayOutputStream) -> Unit) {
        if (closedFlag.get()) throw IOException("link closed")
        val out = ByteArrayOutputStream()
        build(out)
        Frame.pad(out)
        val bytes = out.toByteArray()
        try {
            // The accessory driver handles at most 16 KiB per write request.
            var off = 0
            while (off < bytes.size) {
                val n = minOf(16 * 1024, bytes.size - off)
                output.write(bytes, off, n)
                off += n
            }
            output.flush()
        } catch (e: IOException) {
            state = State.CLOSED
            throw e
        }
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
