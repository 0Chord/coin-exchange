package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec

data class FundsOrderDeliveryLimits(
    val maxReadEntries: Int = 64,
    val maxReadBytes: Long = 256L * 1_024,
    val maxInFlightEntries: Int = 64,
    val maxInFlightBytes: Long = 512L * 1_024,
    val ackBatchSize: Int = 16,
    val ackDelayNs: Long = 2_000_000,
    val attemptTimeoutNs: Long = 3_000_000_000,
    val reconnectDelayNs: Long = 50_000_000,
    val busyMinDelayNs: Long = 1_000_000,
    val busyMaxDelayNs: Long = 20_000_000,
    val keepAliveNs: Long = 500_000_000,
    val shutdownTimeoutMs: Long = 5_000,
) {
    init {
        require(maxReadEntries in 1..256 && maxReadBytes in 1..256L * 1_024)
        require(maxInFlightEntries in 1..1_024 && maxInFlightBytes in SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES.toLong()..512L * 1_024)
        require(ackBatchSize in 1..16 && ackDelayNs in 1..2_000_000)
        require(attemptTimeoutNs in 1..3_000_000_000 && reconnectDelayNs in 1..50_000_000)
        require(busyMinDelayNs > 0 && busyMaxDelayNs in busyMinDelayNs..20_000_000)
        require(keepAliveNs > 0 && keepAliveNs < attemptTimeoutNs && shutdownTimeoutMs in 1..5_000)
    }
}
