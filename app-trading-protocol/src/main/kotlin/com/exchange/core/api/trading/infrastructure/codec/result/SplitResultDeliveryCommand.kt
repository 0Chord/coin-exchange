package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext

sealed interface SplitResultDeliveryCommand {
    data object DescribePeer : SplitResultDeliveryCommand

    data object ExpireDue : SplitResultDeliveryCommand

    data class Apply(
        val result: MatchingResultEnvelope,
    ) : SplitResultDeliveryCommand

    data class ApplyBatch(
        val results: List<MatchingResultEnvelope>,
    ) : SplitResultDeliveryCommand

    data class Progress(
        val stream: MatchingResultStream,
        val context: TradingMarketContext,
    ) : SplitResultDeliveryCommand

    data class RecordAck(
        val ack: MatchingFundsSettledAck,
    ) : SplitResultDeliveryCommand
}
