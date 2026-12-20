package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan

internal class SettlementValidation(
    private val reservationCalculator: OrderReservationCalculator,
    private val feeReserveCalculator: TradingFeeReserveCalculator,
) {
    fun validateOrder(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        allowedImmediateLimit: TimeInForce?,
    ) {
        require(order.marketId == market.marketId)
        if (order.orderType == OrderType.LIMIT) {
            require(
                order.timeInForce == TimeInForce.GTC || order.timeInForce == TimeInForce.GTD ||
                    order.timeInForce == allowedImmediateLimit,
            )
            require(order.price != null && order.quoteBudget == null)
            require(requireNotNull(order.quantity).value > 0)
        } else {
            require(order.timeInForce == TimeInForce.IOC && order.price == null && market.supportsMarketOrders())
            if (order.side == Side.BUY) {
                require(order.quantity == null && requireNotNull(order.quoteBudget).value > 0)
            } else {
                require(order.quoteBudget == null && requireNotNull(order.quantity).value > 0)
            }
        }
    }

    fun makerMarket(
        market: MarketDefinition,
        original: MarketDefinition?,
    ): MarketDefinition {
        if (original == null && !market.rules.isPublished) return market
        require(original != null && market.hasSameExecutionUnits(original)) { "missing or incompatible maker terms" }
        return original
    }

    fun validateSingleReservations(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        makerMarket: MarketDefinition,
        maker: OrderReservation,
        taker: OrderReservation,
    ) {
        validateInitialReservation(makerMarket, maker)
        require(maker.status == OrderReservationStatus.ACTIVE) { "settlement reservation must be active" }
        validateInitialReservation(market, taker)
        require(taker.status == OrderReservationStatus.ACTIVE) { "settlement reservation must be active" }
        validateOriginal(order, taker)
    }

    fun validateRemainingHold(
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
        nextHold: Long,
        unrelatedHold: Long,
    ) {
        val remaining = Math.subtractExact(reservation.remainingAmount.value, plan.reservedAmountToReduce.value)
        require(nextHold == Math.addExact(remaining, unrelatedHold)) { "settlement must preserve unrelated hold" }
    }

    fun unrelatedHoldAt(
        balance: Balance,
        amount: Long,
    ): Long {
        val hold = balance.hold.value
        require(hold >= amount) { "settlement reservations exceed current hold" }
        return hold - amount
    }

    fun validateTrade(
        trade: SettlementExecution,
        maker: OrderReservation,
        taker: OrderReservation,
    ) {
        require(maker.userId == trade.makerUserId && taker.userId == trade.takerUserId) { "settlement owner mismatch" }
        require(taker.side == trade.side && maker.side != trade.side) { "settlement side mismatch" }
        require(maker.limitPrice == trade.price) { "execution price must match maker price" }
    }

    fun validatePlan(
        market: MarketDefinition,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ): OrderReservation {
        val next = plan.updatedReservation
        validateReservation(market, next)
        require(next.remainingAmount.value == Math.subtractExact(reservation.remainingAmount.value, plan.reservedAmountToReduce.value))
        require(plan.feeAssetId == market.quoteAssetId)
        require(plan.creditAssetId == reservation.side.settlementCreditAsset(market))
        return next
    }

    fun validateExecutions(
        order: OrderAdmissionInput,
        executions: List<SettlementExecution>,
    ) {
        val ledgerIds = if (executions.size > 1) HashSet.newHashSet<String>(executions.size) else null
        executions.forEachIndexed { index, trade ->
            validateExecution(order, trade, ledgerIds)
            if (index > 0) {
                val expectedSequence = Math.addExact(executions[index - 1].engineSequence, 1L)
                require(trade.engineSequence == expectedSequence) { "settlement sequence is not contiguous" }
            }
        }
    }

    fun validateExecution(
        order: OrderAdmissionInput,
        trade: SettlementExecution,
        ledgerIds: MutableSet<String>? = null,
    ) {
        require(trade.marketId == order.marketId && trade.takerOrderId == order.orderId && trade.takerUserId == order.userId)
        require(trade.side == order.side && trade.makerOrderId != trade.takerOrderId)
        require(trade.engineSequence > 0 && trade.quantity.value > 0)
        require(
            trade.ledgerTransactionId.isNotBlank() && (ledgerIds == null || ledgerIds.add(trade.ledgerTransactionId)),
        ) { "duplicate or blank settlement ledger ID" }
    }

    fun validateOriginal(
        order: OrderAdmissionInput,
        reservation: OrderReservation,
    ) {
        require(order.matchesReservation(reservation)) { "settlement reservation must match original order" }
    }

    fun validateInitialReservation(
        market: MarketDefinition,
        reservation: OrderReservation,
    ) {
        try {
            validateReservation(market, reservation)
        } catch (failure: IllegalArgumentException) {
            throw InitialReservationValidationFailure(failure)
        }
    }

    fun validateReservation(
        market: MarketDefinition,
        reservation: OrderReservation,
    ) {
        require(reservation.marketId == market.marketId && reservation.releasedAmount == null)
        require(reservation.feePolicySnapshot.productType == FeeProductType.SPOT)
        require(reservation.status != OrderReservationStatus.RELEASED)
        val initial =
            reservationCalculator.calculate(
                market,
                reservation.side,
                reservation.limitPrice,
                reservation.initialQuantity,
                reservation.feePolicySnapshot,
                reservation.orderType,
                reservation.quoteBudget,
            )
        require(reservation.assetId == initial.assetId)
        require(
            reservation.reservedAmount == initial.totalReserveAmount && reservation.initialFeeReserveAmount == initial.feeReserveAmount,
        ) {
            "initial settlement reservation amount mismatch"
        }
        if (reservation.status == OrderReservationStatus.SETTLED) {
            require(reservation.remainingFeeReserveAmount == Amount.ZERO)
            return
        }
        if (reservation.orderType == OrderType.MARKET) {
            require(reservation.remainingFeeReserveAmount == Amount.ZERO)
            if (reservation.side == Side.SELL) {
                val remaining = requireNotNull(reservation.remainingQuantity)
                market.requireQuantityUnits(remaining)
                require(reservation.remainingAmount.value == remaining.value)
            } else {
                require(reservation.remainingQuantity == null && reservation.remainingAmount <= requireNotNull(reservation.quoteBudget))
            }
            return
        }
        val remaining = requireNotNull(reservation.remainingQuantity)
        market.requireQuantityUnits(remaining)
        val unchanged = remaining == reservation.initialQuantity
        val tradeReserve =
            when {
                unchanged -> initial.tradeReserveAmount
                reservation.side == Side.SELL -> Amount(remaining.value)
                else -> market.quoteAmount(requireNotNull(reservation.limitPrice), remaining)
            }
        val fee =
            when {
                reservation.side == Side.SELL -> {
                    Amount.ZERO
                }

                unchanged && reservation.feeRemainder == FeeRemainder.ZERO -> {
                    initial.feeReserveAmount
                }

                else -> {
                    feeReserveCalculator.calculateReserve(
                        tradeReserve,
                        reservation.feePolicySnapshot.maximumRate(),
                        reservation.feeRemainder,
                    )
                }
            }
        require(reservation.remainingFeeReserveAmount == fee)
        require(reservation.remainingAmount.value == Math.addExact(tradeReserve.value, fee.value)) {
            "remaining settlement reservation amount mismatch"
        }
    }
}
