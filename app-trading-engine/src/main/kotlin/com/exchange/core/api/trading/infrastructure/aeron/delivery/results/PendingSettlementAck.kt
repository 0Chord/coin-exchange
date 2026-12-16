package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryTransport.Frame
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck

internal data class PendingSettlementAck(
    val stream: SettlementStream,
    val epoch: Long,
    val ack: MatchingFundsSettledAck,
    val frame: Frame,
)
