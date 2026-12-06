package dev.capitata.aoalink

import java.nio.ByteBuffer

/**
 * HELLO / HELLO_ACK payload: `"AOAL" (4) | protocol (2, big-endian) | app id length (1) | app id`.
 *
 * The app id keeps two apps that use aoa-link from talking to each other by
 * mistake. It is not authentication: the id is public, so it stops accidental
 * mix-ups, not a hostile app that copies the id.
 */
data class Hello(val protocol: Int, val app: String) {
    init {
        require(protocol in 0..0xFFFF) { "protocol version out of range: $protocol" }
        require(isValidAppId(app)) { "invalid app id: $app" }
    }

    fun encode(): ByteArray {
        val id = app.toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(7 + id.size)
            .put(MAGIC).putShort(protocol.toShort()).put(id.size.toByte()).put(id)
            .array()
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        private val MAGIC = "AOAL".toByteArray(Charsets.US_ASCII)
        private val APP_ID = Regex("[A-Za-z0-9._-]{1,64}")

        fun isValidAppId(app: String) = APP_ID.matches(app)

        fun decode(p: ByteArray): Hello? {
            if (p.size < 7 || !p.copyOfRange(0, 4).contentEquals(MAGIC)) return null
            val protocol = ((p[4].toInt() and 0xFF) shl 8) or (p[5].toInt() and 0xFF)
            val len = p[6].toInt() and 0xFF
            if (p.size != 7 + len) return null
            val app = String(p, 7, len, Charsets.US_ASCII)
            if (!isValidAppId(app)) return null
            return Hello(protocol, app)
        }
    }
}
