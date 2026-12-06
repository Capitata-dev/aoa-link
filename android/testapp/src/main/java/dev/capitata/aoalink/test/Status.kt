package dev.capitata.aoalink.test

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * State shared by [LinkService] (which changes it) and [MainActivity] (which shows it).
 * The screen polls [revision] and redraws when it changes.
 */
object Status {
    enum class State(val label: String, val color: Int) {
        Waiting("待機中", R.color.state_wait),
        Asking("使用許可を待っています", R.color.state_ask),
        Opening("ハンドシェイク中", R.color.state_ask),
        Connected("接続中", R.color.state_ok),
        Closed("切断", R.color.state_off),
    }

    @Volatile var state = State.Waiting
        private set
    @Volatile var detail = ""
        private set

    val received = AtomicLong()
    val sent = AtomicLong()
    val revision = AtomicInteger()

    private const val MAX_LINES = 300
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun set(s: State, d: String) {
        state = s
        detail = d
        revision.incrementAndGet()
    }

    fun say(s: String) {
        synchronized(lines) {
            lines.addLast("${clock.format(Date())}  $s")
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        revision.incrementAndGet()
    }

    fun log(): String = synchronized(lines) { lines.joinToString("\n") }

    fun bytes(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1 shl 20 -> "%.1f KiB".format(n / 1024.0)
        n < 1L shl 30 -> "%.1f MiB".format(n / 1048576.0)
        else -> "%.2f GiB".format(n / 1073741824.0)
    }
}
