package com.exchange.core.api.trading.infrastructure.history.snapshot

import java.io.FilterOutputStream
import java.io.OutputStream

internal class SnapshotLimitOutput(
    target: OutputStream,
    private val maximum: Long,
    private val role: String,
) : FilterOutputStream(target) {
    private var produced = 0L

    override fun write(value: Int) {
        reserve(1)
        out.write(value)
    }

    override fun write(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        reserve(length)
        out.write(bytes, offset, length)
    }

    private fun reserve(amount: Int) {
        produced = Math.addExact(produced, amount.toLong())
        require(produced <= maximum) { "$role snapshot exceeds its configured bound" }
    }
}
