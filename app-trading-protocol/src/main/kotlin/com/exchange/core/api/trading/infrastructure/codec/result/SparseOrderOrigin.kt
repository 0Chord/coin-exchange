package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.BatchPolicyStamp
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.PolicyStamp

/** 묶음의 첫 주문에서 공통 값과 원본 예약을 다시 만들 수 있는 주문만 축약한다. */
internal object SparseOrderOrigin {
    fun canRepresent(
        anchor: FundsOrderDispatch,
        origin: FundsOrderDispatch,
        allowMarket: Boolean,
        allowLimitIoc: Boolean,
        allowLimitFok: Boolean,
    ): Boolean {
        val order = origin.order
        val reservation = origin.reservation
        val market = anchor.context.market
        if (!hasSharedContext(anchor, origin) || !hasInitialReservation(anchor, origin)) return false
        if (origin.context.stamp != null) {
            if (order.orderType != OrderType.LIMIT || order.timeInForce != TimeInForce.GTC) return false
            origin.requirePolicyOrigin()
        }
        OrderWireChecks.requireOrderPolicy(market, order)
        return if (order.orderType == OrderType.MARKET) {
            allowMarket && market.marketOrderProtectionBps != null && order.timeInForce == TimeInForce.IOC && order.price == null &&
                reservation.initialFeeReserveAmount == Amount.ZERO &&
                if (order.side == Side.BUY) {
                    order.quantity == null && order.quoteBudget == reservation.reservedAmount
                } else {
                    order.quoteBudget == null && order.quantity?.value == reservation.reservedAmount.value
                }
        } else {
            val supportedDuration =
                when (order.timeInForce) {
                    TimeInForce.GTC -> true
                    TimeInForce.IOC -> allowLimitIoc
                    TimeInForce.FOK -> allowLimitFok
                    TimeInForce.GTD -> false
                }
            order.orderType == OrderType.LIMIT && supportedDuration && order.price != null &&
                order.quantity != null && order.quoteBudget == null
        }
    }

    private fun hasSharedContext(
        anchor: FundsOrderDispatch,
        origin: FundsOrderDispatch,
    ): Boolean {
        val order = origin.order
        val sequence = origin.dispatchSequence
        val shared = anchor.context
        val context = origin.context
        if (context.market != shared.market || context.ordinal != shared.ordinal ||
            context.feePolicySnapshot != shared.feePolicySnapshot || !BatchPolicyStamp.canShare(shared.stamp, context.stamp)
        ) {
            return false
        }
        return origin.inputContractVersion == 2 && !origin.isCancellation && origin.stream == anchor.stream &&
            sequence > 0 && origin.admissionSequence == sequence &&
            origin.marketAdmissionSequence == sequence && order.marketId == anchor.stream.marketId &&
            order.orderId == TradingIdentifiers.order(anchor.stream.fundsLineage, sequence)
    }

    private fun hasInitialReservation(
        anchor: FundsOrderDispatch,
        origin: FundsOrderDispatch,
    ): Boolean {
        val order = origin.order
        val reservation = origin.reservation
        val market = anchor.context.market
        val feePolicy = anchor.context.feePolicySnapshot
        val asset = if (order.side == Side.BUY) market.quoteAssetId else market.baseAssetId
        return reservation.marketId == order.marketId && reservation.orderId == order.orderId &&
            reservation.userId == order.userId && reservation.side == order.side && reservation.assetId == asset &&
            reservation.orderType == order.orderType && reservation.quoteBudget == order.quoteBudget &&
            reservation.limitPrice == order.price &&
            reservation.initialQuantity == order.quantity && reservation.remainingQuantity == order.quantity &&
            reservation.remainingAmount == reservation.reservedAmount && reservation.feePolicySnapshot == feePolicy &&
            reservation.remainingFeeReserveAmount == reservation.initialFeeReserveAmount &&
            reservation.status == OrderReservationStatus.ACTIVE && reservation.feeRemainder.numerator == 0L &&
            reservation.releasedAmount == null
    }

    fun restore(
        anchor: FundsOrderDispatch,
        sequence: Long,
        userId: UserId,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        reservedAmount: Amount,
        initialFee: Amount,
        quoteBudget: Amount? = null,
        timeInForce: TimeInForce = TimeInForce.GTC,
        stamp: PolicyStamp? = null,
    ): FundsOrderDispatch {
        val stream = anchor.stream
        require(BatchPolicyStamp.canShare(anchor.context.stamp, stamp))
        require(stamp == null || (price != null && timeInForce == TimeInForce.GTC))
        val context = if (stamp == null) anchor.context else anchor.context.copy(stamp = stamp)
        val orderId = TradingIdentifiers.order(stream.fundsLineage, sequence)
        val asset = if (side == Side.BUY) context.market.quoteAssetId else context.market.baseAssetId
        val orderType = if (price == null) OrderType.MARKET else OrderType.LIMIT
        val duration = if (price == null) TimeInForce.IOC else timeInForce
        val order = OrderAdmissionInput(stream.marketId, orderId, userId, side, orderType, duration, price, quantity, quoteBudget)
        OrderWireChecks.requireOrderPolicy(context.market, order)
        val reservation =
            OrderReservation.restore(
                marketId = stream.marketId,
                orderId = orderId,
                userId = userId,
                side = side,
                assetId = asset,
                limitPrice = price,
                initialQuantity = quantity,
                remainingQuantity = quantity,
                reservedAmount = reservedAmount,
                remainingAmount = reservedAmount,
                feePolicySnapshot = context.feePolicySnapshot,
                initialFeeReserveAmount = initialFee,
                remainingFeeReserveAmount = initialFee,
                status = OrderReservationStatus.ACTIVE,
                orderType = orderType,
                quoteBudget = quoteBudget,
            )
        return FundsOrderDispatch(
            stream,
            dispatchSequence = sequence,
            admissionSequence = sequence,
            marketAdmissionSequence = sequence,
            order = order,
            reservation = reservation,
            context = context,
            inputContractVersion = 2,
        ).also { it.requirePolicyOrigin() }
    }
}
