package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

internal data class ResultFlight(
    val stream: SettlementStream,
    val firstSequence: Long,
    val lastSequence: Long,
    val epoch: Long,
    val bytes: Int,
    val sentAt: Long,
) {
    val entryCount: Int get() = (lastSequence - firstSequence + 1).toInt()
}
