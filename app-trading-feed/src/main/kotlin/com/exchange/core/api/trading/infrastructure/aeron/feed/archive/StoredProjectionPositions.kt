package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

internal data class StoredProjectionPositions(
    val admissions: Long,
    val matches: Map<String, Long>,
    val settlements: Map<String, Long>,
    val financial: Map<String, Long>,
    val ledger: Long,
) {
    fun wentBackFrom(previous: StoredProjectionPositions): Boolean =
        admissions < previous.admissions || ledger < previous.ledger ||
            matches.any { (market, through) -> through < previous.matches.getValue(market) } ||
            settlements.any { (market, through) -> through < previous.settlements.getValue(market) } ||
            financial.any { (market, through) -> through < previous.financial.getValue(market) }
}
