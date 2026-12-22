package com.exchange.core.api.market.application.model

import com.exchange.core.common.MarketId
import com.exchange.core.trading.policy.PolicyCodec

class PolicyConfiguration(
    val canonical: ByteArray,
    val streams: Map<MarketId, Long>,
) {
    val hash = PolicyCodec.hash(canonical)
}
