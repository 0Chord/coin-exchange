package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandEnvelope
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.RequestToken

sealed interface SplitOrderDeliveryCommand {
    data object DescribePeer : SplitOrderDeliveryCommand

    data class InitializeRole(
        val topologySha256: String,
    ) : SplitOrderDeliveryCommand

    class ApplyPolicy(
        val frame: PolicyFrame,
        val signature: ByteArray,
    ) : SplitOrderDeliveryCommand

    data class ActivateMarkets(
        val previousTopologySha256: String,
        val nextTopologySha256: String,
    ) : SplitOrderDeliveryCommand

    data class Control(
        val command: BoundedTradingCommand,
    ) : SplitOrderDeliveryCommand

    data class ControlBatch(
        val commands: List<BoundedCommandEnvelope>,
        val batchAcceptedReplies: Boolean = false,
        val includeSettlementProgress: Boolean = false,
        val acceptsPolicyReplies: Boolean = false,
    ) : SplitOrderDeliveryCommand

    data class Apply(
        val input: FundsOrderDispatch,
    ) : SplitOrderDeliveryCommand

    data class ApplyBatch(
        val inputs: List<FundsOrderDispatch>,
    ) : SplitOrderDeliveryCommand

    data class Cancel(
        val token: RequestToken,
        val intent: CancelIntent,
    ) : SplitOrderDeliveryCommand

    data class RecordAck(
        val ack: FundsMatchingAppliedAck,
    ) : SplitOrderDeliveryCommand
}
