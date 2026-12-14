package com.exchange.core.trading.funding.state

import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import java.time.Instant

data class FundsResultReceipt(
    val result: MatchingResultEnvelope,
    val appliedAt: Instant,
) {
    val canonicalBytes: Long = result.canonicalBytes
}
