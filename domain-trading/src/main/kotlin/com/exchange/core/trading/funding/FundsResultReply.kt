package com.exchange.core.trading.funding

import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck

data class FundsResultReply(
    val status: FundsResultStatus,
    val ack: MatchingFundsSettledAck? = null,
    val expectedSequence: Long? = null,
)

internal val appliedFundsResult = FundsResultReply(FundsResultStatus.APPLIED)
