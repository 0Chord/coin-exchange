package com.exchange.core.settlement

import com.exchange.core.fee.LiquidityRole
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan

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
        makerMarkets: Map<TradingOrderKey, MarketDefinition>,
    ): OrderSettlementCandidate {
        val takerKey = TradingOrderKey(market.marketId, order.orderId)
        val originals = if (makerMarkets.isEmpty()) null else ArrayList<MarketDefinition>(trades.size)
        for ((index, trade) in trades.withIndex()) {
            val key = TradingOrderKey(market.marketId, trade.makerOrderId)
            val original = validation.makerMarket(market, if (originals == null) null else makerMarkets[key])
            originals?.add(original)
            include(key, original)
            if (index == 0) include(takerKey, market)
        }
        validation.validateOriginal(order, reservations.getValue(takerKey))
        for ((key, hold) in holds) hold.checkCoverage(balanceAt(initialBalances, key))

        val settlements = ArrayList<FillSettlement>(trades.size)
        for ((index, trade) in trades.withIndex()) {
            val makerKey = TradingOrderKey(market.marketId, trade.makerOrderId)
            settlements.add(settle(trade, makerKey, takerKey, originals?.get(index) ?: market))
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

    private fun include(
        key: TradingOrderKey,
        original: MarketDefinition,
    ) {
        if (key in reservations) return
        val reservation = requireNotNull(initialReservations[key]) { "settlement reservation is missing" }
        validation.validateInitialReservation(original, reservation)
        require(reservation.status == OrderReservationStatus.ACTIVE) { "settlement reservation must be active" }
        reservations[key] = reservation
        val hold = holds.getOrPut(balanceKeyOf(reservation)) { SettlementHold() }
        hold.include(reservation.remainingAmount)
    }

    private fun settle(
        trade: SettlementExecution,
        makerKey: TradingOrderKey,
        takerKey: TradingOrderKey,
        makerMarket: MarketDefinition,
    ): FillSettlement {
        val maker = reservations.getValue(makerKey)
        val taker = reservations.getValue(takerKey)
        validation.validateTrade(trade, maker, taker)
        val makerPlan = fillCalculator.calculate(makerMarket, maker, trade.price, trade.quantity, LiquidityRole.MAKER)
        val takerPlan = fillCalculator.calculate(market, taker, trade.price, trade.quantity, LiquidityRole.TAKER)
        accumulate(makerMarket, makerKey, maker, makerPlan)
        accumulate(market, takerKey, taker, takerPlan)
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
        original: MarketDefinition,
        orderKey: TradingOrderKey,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ) {
        val next = validation.validatePlan(original, reservation, plan)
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
