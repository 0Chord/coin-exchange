package com.exchange.core.api.trading.infrastructure.history.storage

internal class HistoryKey(
    val bytes: ByteArray,
) {
    private val hash = bytes.contentHashCode()

    override fun equals(other: Any?): Boolean = other is HistoryKey && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = hash
}
