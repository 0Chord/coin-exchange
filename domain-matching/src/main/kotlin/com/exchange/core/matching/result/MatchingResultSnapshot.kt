package com.exchange.core.matching.result

import com.exchange.core.common.MarketId

@ConsistentCopyVisibility
data class MatchingResultSnapshot internal constructor(
    val results: List<MatchingCommandResult>,
    val lastEngineSequences: Map<MarketId, Long>,
)
