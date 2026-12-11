package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side

/**
 * 사용자·자산별 예약 잔고 가운데 한 주문에 묶인 금액을 추적한다.
 * [reservedAmount]와 [remainingAmount]에는 각각 최초 수수료 예약액과 남은 수수료 예약액이 포함된다.
 * 수수료는 접수 시 고정한 [feePolicySnapshot]으로 계산한다.
 *
 * @property feeRemainder 다음 체결로 넘기는 최소 금액 단위 미만 수수료
 * @property releasedAmount 취소 때 반환한 금액. 예전 RELEASED 기록의 null은 반환액 미상이다.
 */
data class OrderReservation(
    val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
    val order: ReservedOrder,
    val assetId: AssetId,
    val reservedAmount: Amount,
    val remainingAmount: Amount,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    val initialFeeReserveAmount: Amount,
    val remainingFeeReserveAmount: Amount,
    val status: OrderReservationStatus,
    val feeRemainder: FeeRemainder = FeeRemainder.ZERO,
    val releasedAmount: Amount? = null,
) {
    val side: Side get() = order.side
    val orderType: OrderType get() = order.orderType
    val limitPrice: Price? get() = order.limitPrice
    val initialQuantity: Quantity? get() = order.initialQuantity
    val remainingQuantity: Quantity? get() = order.remainingQuantity
    val quoteBudget: Amount? get() = order.quoteBudget
    private val remainingTradeReserveAmount: Amount get() = Amount(remainingAmount.value - remainingFeeReserveAmount.value)

    init {
        if (order is ReservedMarketBuy) {
            require(reservedAmount == order.quoteBudget) {
                "market BUY must reserve its complete quote budget"
            }
            require(initialFeeReserveAmount.isZero() && remainingFeeReserveAmount.isZero()) {
                "market BUY fees are consumed from its total quote budget"
            }
        }
        require(reservedAmount.value > 0) {
            "reserved amount must be positive"
        }

        require(remainingAmount <= reservedAmount) {
            "remaining amount must not exceed reserved amount"
        }

        require(initialFeeReserveAmount <= reservedAmount) {
            "initial fee reserve must not exceed reserved amount"
        }

        require(remainingFeeReserveAmount <= initialFeeReserveAmount) {
            "remaining fee reserve must not exceed initial fee reserve"
        }

        require(remainingFeeReserveAmount <= remainingAmount) {
            "remaining fee reserve must not exceed remaining reserved amount"
        }

        require(
            releasedAmount == null ||
                (status == OrderReservationStatus.RELEASED && releasedAmount.value > 0 && releasedAmount <= reservedAmount),
        ) {
            "released amount must be positive, within reserved amount and only belong to RELEASED"
        }

        val quantityLeft = remainingQuantity
        when (status) {
            OrderReservationStatus.ACTIVE -> {
                require(quantityLeft == null || !quantityLeft.isZero()) {
                    "active reservation must have remaining quantity"
                }

                require(!remainingAmount.isZero()) {
                    "active reservation must have remaining amount"
                }
            }

            OrderReservationStatus.SETTLED -> {
                require(quantityLeft == null || quantityLeft.isZero()) {
                    "settled reservation must not have remaining quantity"
                }

                require(remainingAmount.isZero()) {
                    "settled reservation must not have remaining amount"
                }
            }

            OrderReservationStatus.RELEASED -> {
                require(remainingAmount.isZero()) {
                    "released reservation must not have remaining amount"
                }
            }
        }
    }

    /** 승인 수신·복원에서 [create]와 같은 최초 예약인지 새 객체 없이 대조한다. */
    fun matchesInitial(
        marketId: MarketId,
        orderId: OrderId,
        userId: UserId,
        side: Side,
        limitPrice: Price?,
        quantity: Quantity?,
        requirement: ReservationRequirement,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): Boolean =
        this.marketId == marketId &&
            this.orderId == orderId &&
            this.userId == userId &&
            this.side == side &&
            this.orderType == orderType &&
            order.matchesInitial(limitPrice, quantity, quoteBudget) &&
            assetId == requirement.assetId &&
            reservedAmount == requirement.totalReserveAmount &&
            remainingAmount == requirement.totalReserveAmount &&
            this.feePolicySnapshot == feePolicySnapshot &&
            initialFeeReserveAmount == requirement.feeReserveAmount &&
            remainingFeeReserveAmount == requirement.feeReserveAmount &&
            status == OrderReservationStatus.ACTIVE &&
            feeRemainder == FeeRemainder.ZERO &&
            releasedAmount == null

    /** 취소 시 반환액을 기록한 새 예약을 반환한다. 남은 수량은 취소된 수량으로 보존한다. */
    fun release(): OrderReservation {
        check(status == OrderReservationStatus.ACTIVE) {
            "only active reservation can be released"
        }

        return copy(
            remainingAmount = Amount.ZERO,
            remainingFeeReserveAmount = Amount.ZERO,
            status = OrderReservationStatus.RELEASED,
            releasedAmount = remainingAmount,
        )
    }

    internal fun applySettlement(
        nextRemainingQuantity: Quantity?,
        reservedAmountToReduce: Amount,
        feeReserveAmountToReduce: Amount,
        nextFeeRemainder: FeeRemainder,
    ): OrderReservation {
        check(status == OrderReservationStatus.ACTIVE) { "only active reservation can be filled" }
        val nextOrder =
            if (nextRemainingQuantity == null) {
                require(order is ReservedMarketBuy) { "quantity fill requires a remaining quantity" }
                order
            } else {
                val quantityOrder =
                    requireNotNull(order as? ReservedQuantityOrder) { "quantity fill requires a quantity order" }
                require(nextRemainingQuantity < quantityOrder.remainingQuantity) {
                    "fill must decrease remaining quantity"
                }
                quantityOrder.withRemainingQuantity(nextRemainingQuantity)
            }
        val tradeReserveAmountToReduce = reservedAmountToReduce.value - feeReserveAmountToReduce.value
        require(tradeReserveAmountToReduce > 0) { "trade reserve amount to reduce must be positive" }
        require(tradeReserveAmountToReduce <= remainingTradeReserveAmount.value) {
            "trade reserve amount to reduce must not exceed remaining trade reserve"
        }
        require(feeReserveAmountToReduce <= remainingFeeReserveAmount) {
            "fee reserve amount to reduce must not exceed remaining fee reserve"
        }

        val nextRemainingAmount = Amount(remainingAmount.value - reservedAmountToReduce.value)
        val nextFeeReserve = Amount(remainingFeeReserveAmount.value - feeReserveAmountToReduce.value)
        val settled = nextRemainingQuantity?.isZero() ?: nextRemainingAmount.isZero()

        return copy(
            order = nextOrder,
            remainingAmount = nextRemainingAmount,
            remainingFeeReserveAmount = nextFeeReserve,
            status = if (settled) OrderReservationStatus.SETTLED else OrderReservationStatus.ACTIVE,
            feeRemainder = nextFeeRemainder,
        )
    }

    companion object {
        /** 계산된 [requirement]로 활성 예약을 만든다. 실제 잔고 예약은 호출부가 적용한다. */
        fun create(
            marketId: MarketId,
            orderId: OrderId,
            userId: UserId,
            side: Side,
            limitPrice: Price?,
            quantity: Quantity?,
            requirement: ReservationRequirement,
            feePolicySnapshot: TradingFeePolicySnapshot,
            orderType: OrderType = OrderType.LIMIT,
            quoteBudget: Amount? = null,
        ): OrderReservation =
            create(
                marketId = marketId,
                orderId = orderId,
                userId = userId,
                order = ReservedOrder.fromRecord(side, orderType, limitPrice, quantity, quantity, quoteBudget),
                requirement = requirement,
                feePolicySnapshot = feePolicySnapshot,
            )

        internal fun create(
            marketId: MarketId,
            orderId: OrderId,
            userId: UserId,
            order: ReservedOrder,
            requirement: ReservationRequirement,
            feePolicySnapshot: TradingFeePolicySnapshot,
        ): OrderReservation =
            OrderReservation(
                marketId = marketId,
                orderId = orderId,
                userId = userId,
                order = order,
                assetId = requirement.assetId,
                reservedAmount = requirement.totalReserveAmount,
                remainingAmount = requirement.totalReserveAmount,
                feePolicySnapshot = feePolicySnapshot,
                initialFeeReserveAmount = requirement.feeReserveAmount,
                remainingFeeReserveAmount = requirement.feeReserveAmount,
                status = OrderReservationStatus.ACTIVE,
                feeRemainder = FeeRemainder.ZERO,
            )

        /** 저장된 필드를 기존 순서로 읽은 다음 주문 종류에 맞는 예약을 복원한다. */
        fun restore(
            marketId: MarketId,
            orderId: OrderId,
            userId: UserId,
            side: Side,
            assetId: AssetId,
            limitPrice: Price?,
            initialQuantity: Quantity?,
            remainingQuantity: Quantity?,
            reservedAmount: Amount,
            remainingAmount: Amount,
            feePolicySnapshot: TradingFeePolicySnapshot,
            initialFeeReserveAmount: Amount,
            remainingFeeReserveAmount: Amount,
            status: OrderReservationStatus,
            feeRemainder: FeeRemainder = FeeRemainder.ZERO,
            releasedAmount: Amount? = null,
            orderType: OrderType = OrderType.LIMIT,
            quoteBudget: Amount? = null,
        ): OrderReservation =
            OrderReservation(
                marketId = marketId,
                orderId = orderId,
                userId = userId,
                order = ReservedOrder.fromRecord(side, orderType, limitPrice, initialQuantity, remainingQuantity, quoteBudget),
                assetId = assetId,
                reservedAmount = reservedAmount,
                remainingAmount = remainingAmount,
                feePolicySnapshot = feePolicySnapshot,
                initialFeeReserveAmount = initialFeeReserveAmount,
                remainingFeeReserveAmount = remainingFeeReserveAmount,
                status = status,
                feeRemainder = feeRemainder,
                releasedAmount = releasedAmount,
            )
    }
}
