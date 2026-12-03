package com.geniex.demo

import java.util.Locale

internal class DownloadMeter {
    data class State(val text: String, val percent: Int?)
    private var lastBytes: Long? = null
    private var lastTime = 0L
    private var rate: Double? = null

    fun update(done: Long, total: Long?, now: Long): State {
        val previous = lastBytes
        if (previous == null || done < previous || now < lastTime) {
            lastBytes = done
            lastTime = now
            rate = null
        } else if (now - lastTime >= 500L) {
            val sample = (done - previous) * 1000.0 / (now - lastTime)
            rate = rate?.let { 0.6 * it + 0.4 * sample } ?: sample
            lastBytes = done
            lastTime = now
        }
        val validTotal = total?.takeIf { it > 0 && it >= done }
        val fraction = validTotal?.let { done.toDouble() / it }
        val percent = fraction?.let { (it * 100).toInt().coerceIn(0, 100) }
        val speed = rate?.let { fmt(it / 1e6) + " MB/s" } ?: "measuring…"
        val amount = if (validTotal != null) "${fmt(done / 1e6)} / ${fmt(validTotal / 1e6)} MB" else "${fmt(done / 1e6)} MB (total unknown)"
        val eta = if (validTotal != null && rate != null && rate!! > 0.0) {
            val seconds = ((validTotal - done) / rate!!).toLong().coerceAtLeast(0)
            "${seconds / 60}m ${seconds % 60}s remaining"
        } else "ETA unavailable"
        val header = fraction?.let { fmt(it * 100) + "%" } ?: "Downloading…"
        return State(listOf(header, amount, speed, eta).joinToString("\n"), percent)
    }

    private fun fmt(value: Double) = String.format(Locale.US, "%.1f", value)
}
