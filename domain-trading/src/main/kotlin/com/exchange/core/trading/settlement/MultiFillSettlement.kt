package com.exchange.core.trading.settlement

import com.exchange.core.fee.LiquidityRole
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey

/** 한 주문의 체결 후보만 모은다. 잔고와 예약은 처음 변경된 순서로 반환한다. */
internal class MultiFillSettlement(
    private val market: MarketDefinition,
    private val initialReservations: Map<TradingOrderKey, OrderReservation>,
    private val initialBalances: Map<TradingBalanceKey, Balance>,
    private val validation: SettlementValidation,
    private val fillCalculator: OrderFillSettlementCalculator,
    private val ledgerTransactions: SettlementLedgerTransactions,
) {
    private val reservations = linkedMapOf<TradingOrderKey, OrderReservation>()
    private val balances = linkedMapOf<TradingBalanceKey, Balance>()
    private val holds = hashMapOf<TradingBalanceKey, SettlementHold>()

    fun calculate(
        order: OrderAdmissionInput,
        trades: List<SettlementExecution>,
    ): OrderSettlementCandidate {
        val takerKey = TradingOrderKey(market.marketId, order.orderId)
        for ((index, trade) in trades.withIndex()) {
            include(TradingOrderKey(market.marketId, trade.makerOrderId))
            if (index == 0) include(takerKey)
        }
        validation.validateOriginal(order, reservations.getValue(takerKey))
        for ((key, hold) in holds) hold.checkCoverage(balanceAt(initialBalances, key))

        val settlements = ArrayList<FillSettlement>(trades.size)
        for (trade in trades) {
            val makerKey = TradingOrderKey(market.marketId, trade.makerOrderId)
            settlements.add(settle(trade, makerKey, takerKey))
        }
        return OrderSettlementCandidate(
            order,
            market,
            settlements,
            balances.mapNotNull { (key, next) ->
                val previous = balanceAt(initialBalances, key)
                if (previous == next) null else BalanceChange(previous, next)
            },
            reservations.map { (key, next) -> ReservationChange(initialReservations.getValue(key), next) },
        )
    }

    private fun include(key: TradingOrderKey) {
        if (key in reservations) return
        val reservation = requireNotNull(initialReservations[key]) { "settlement reservation is missing" }
        validation.validateInitialReservation(market, reservation)
        require(reservation.status == OrderReservationStatus.ACTIVE) { "settlement reservation must be active" }
        reservations[key] = reservation
        val hold = holds.getOrPut(balanceKeyOf(reservation)) { SettlementHold() }
        hold.include(reservation.remainingAmount)
    }

    private fun settle(
        trade: SettlementExecution,
        makerKey: TradingOrderKey,
        takerKey: TradingOrderKey,
    ): FillSettlement {
        val maker = reservations.getValue(makerKey)
        val taker = reservations.getValue(takerKey)
        validation.validateTrade(trade, maker, taker)
        val makerPlan = fillCalculator.calculate(market, maker, trade.price, trade.quantity, LiquidityRole.MAKER)
        val takerPlan = fillCalculator.calculate(market, taker, trade.price, trade.quantity, LiquidityRole.TAKER)
        accumulate(makerKey, maker, makerPlan)
        accumulate(takerKey, taker, takerPlan)
        val transaction =
            ledgerTransactions.create(
                market,
                trade.engineSequence,
                maker,
                makerPlan,
                taker,
                takerPlan,
                trade.ledgerTransactionId,
                trade.occurredAt,
            )
        return FillSettlement(trade, makerPlan, takerPlan, transaction)
    }

    private fun accumulate(
        orderKey: TradingOrderKey,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ) {
        val next = validation.validatePlan(market, reservation, plan)
        val key = balanceKeyOf(reservation)
        val debited = applySettlementHold(currentBalance(key), plan)
        balances[key] = debited
        if (!plan.creditAmount.isZero()) {
            val creditKey = TradingBalanceKey(reservation.userId, plan.creditAssetId)
            balances[creditKey] = currentBalance(creditKey).credit(plan.creditAmount)
        }
        reservations[orderKey] = next
        holds.getValue(key).reduce(plan.reservedAmountToReduce, debited)
    }

    private fun currentBalance(key: TradingBalanceKey): Balance = balances[key] ?: balanceAt(initialBalances, key)
}
