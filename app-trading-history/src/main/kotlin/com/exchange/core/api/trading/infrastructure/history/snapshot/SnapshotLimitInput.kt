package com.exchange.core.api.trading.infrastructure.history.snapshot

import java.io.FilterInputStream
import java.io.InputStream

internal class SnapshotLimitInput(
    source: InputStream,
    private var maximum: Long,
    private val role: String,
) : FilterInputStream(source) {
    private var consumed = 0L
    val remaining: Long get() = maximum - consumed

    fun restrictTo(limit: Long) {
        require(limit in consumed..maximum)
        maximum = limit
    }

    override fun read(): Int =
        `in`.read().also {
            if (it >= 0) consume(1)
        }

    override fun read(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Int =
        `in`.read(bytes, offset, length).also {
            if (it > 0) consume(it)
        }

    private fun consume(amount: Int) {
        consumed = Math.addExact(consumed, amount.toLong())
        require(consumed <= maximum) { "$role snapshot exceeds its configured bound" }
    }
}
