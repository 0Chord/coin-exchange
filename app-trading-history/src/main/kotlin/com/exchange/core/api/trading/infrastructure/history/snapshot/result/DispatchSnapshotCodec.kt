package com.exchange.core.api.trading.infrastructure.history.snapshot.result

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class DispatchSnapshotCodec {
    private val reservations = TradingHistoryCodec(MAX_RESERVATION_BYTES)

    fun writeDispatch(
        output: SnapshotOutput,
        value: FundsOrderDispatch,
        version: Int,
    ) {
        require(version in 1..2 && value.inputContractVersion == version) { "matching input contract differs" }
        require(version == 2 || !value.isCancellation) { "legacy input cannot contain a cancellation" }
        val context = value.context
        if (context.stamp == null) {
            require(!context.market.rules.isPublished && context.market.entryStep == context.market.quantityStep)
        } else {
            require(version == 2 && value.reservation.feePolicySnapshot == context.feePolicySnapshot)
            PolicyOrigin.requireBound(
                context,
                value.order,
                value.stream.fundsLineage,
                value.admissionSequence,
                value.marketAdmissionSequence,
            )
        }
        if (version == 2) {
            output.writeInt(version)
            val kind = if (value.isCancellation) CANCEL_INPUT else NEW_INPUT
            output.writeInt(if (context.stamp == null) kind else kind or POLICY_FLAG)
            if (context.stamp != null) output.blob(PolicyCodec.encodeContext(context), PolicyCodec.MAX_CONTEXT_BYTES)
        }
        output.text(value.stream.marketId.value)
        output.writeLong(value.dispatchSequence)
        output.writeLong(value.admissionSequence)
        output.writeLong(value.marketAdmissionSequence)
        val order = value.order
        require(order.timeInForce != TimeInForce.FOK || version == 2) { "FOK requires split input contract 2" }
        output.text(order.marketId.value)
        output.text(order.orderId.value)
        output.text(order.userId.value)
        output.writeInt(order.side.ordinal)
        output.writeInt(order.orderType.ordinal)
        output.writeInt(order.timeInForce.ordinal)
        output.writeLong(order.price?.value ?: -1L)
        output.writeLong(order.quantity?.value ?: -1L)
        if (order.orderType == OrderType.MARKET) output.nullableLong(order.quoteBudget?.value)
        if (order.timeInForce == TimeInForce.GTD) {
            require(version == 2 && order.orderType == OrderType.LIMIT)
            output.writeLong(requireNotNull(order.expiresAtEpochMillis))
        } else {
            require(order.expiresAtEpochMillis == null)
        }
        output.blob(reservations.encodeReservation(value.reservation), MAX_RESERVATION_BYTES)
        if (version == 2) {
            value.cancel?.let {
                output.text(it.cancelId)
                output.text(it.requestToken.userId.value)
                output.writeInt(it.requestToken.channel)
                output.writeLong(it.requestToken.epoch)
                output.writeLong(it.requestToken.sequence)
                output.writeLong(it.cancelSequence)
                output.writeLong(it.targetInputSequence)
            }
        }
    }

    fun readDispatch(
        input: SnapshotInput,
        streamFor: (MarketId) -> FundsDispatchStream,
        contextFor: (MarketId) -> TradingMarketContext,
        version: Int,
    ): FundsOrderDispatch {
        require(version in 1..2) { "unsupported matching input contract" }
        val kind =
            if (version == 2) {
                require(input.readInt() == version) { "matching input version differs" }
                input.readInt()
            } else {
                NEW_INPUT
            }
        val inputKind = kind and POLICY_FLAG.inv()
        require(inputKind == NEW_INPUT || inputKind == CANCEL_INPUT) { "invalid matching input kind" }
        val applied =
            if (kind and POLICY_FLAG != 0) {
                PolicyCodec.decodeContext(input.blob(PolicyCodec.MAX_CONTEXT_BYTES)).also { require(it.stamp != null) }
            } else {
                null
            }
        val market = MarketId(input.text())
        val static = contextFor(market)
        val context = applied ?: static
        require(static.accepts(context)) { "dispatch market differs from configured execution units" }
        val stream = streamFor(market)
        val dispatch = input.readLong()
        val admission = input.readLong()
        val marketAdmission = input.readLong()
        val orderMarketId = MarketId(input.text())
        val orderId = OrderId(input.text())
        val userId = UserId(input.text())
        val side = input.enum<Side>()
        val orderType = input.enum<OrderType>()
        val timeInForce = input.enum<TimeInForce>()
        require(timeInForce != TimeInForce.FOK || version == 2) { "FOK requires split input contract 2" }
        val price = input.readLong()
        val quantity = input.readLong()
        val budget = if (orderType == OrderType.MARKET) input.nullableLong()?.let(::Amount) else null
        val expiresAt =
            if (timeInForce == TimeInForce.GTD) {
                require(version == 2 && orderType == OrderType.LIMIT)
                input.readLong()
            } else {
                null
            }
        val order =
            OrderAdmissionInput(
                orderMarketId,
                orderId,
                userId,
                side,
                orderType,
                timeInForce,
                price.takeIf { it != -1L }?.let(::Price),
                quantity.takeIf { it != -1L }?.let(::Quantity),
                budget,
                expiresAtEpochMillis = expiresAt,
            )
        if (applied != null) PolicyOrigin.requireBound(applied, order, stream.fundsLineage, admission, marketAdmission)
        val reservation = reservations.decodeReservation(input.blob(MAX_RESERVATION_BYTES))
        val cancel =
            if (inputKind == CANCEL_INPUT) {
                FundsCancelDispatch(
                    input.text(),
                    RequestToken(UserId(input.text()), input.readInt(), input.readLong(), input.readLong()),
                    input.readLong(),
                    input.readLong(),
                )
            } else {
                null
            }
        require(context.feePolicySnapshot == reservation.feePolicySnapshot) { "snapshot dispatch fee terms differ" }
        return FundsOrderDispatch(stream, dispatch, admission, marketAdmission, order, reservation, context, cancel, version)
    }

    companion object {
        const val MAX_RESERVATION_BYTES = 64 * 1_024
        private const val POLICY_FLAG = 4
        private const val NEW_INPUT = 1
        private const val CANCEL_INPUT = 2
    }
}
