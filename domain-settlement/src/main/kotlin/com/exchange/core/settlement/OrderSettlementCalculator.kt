package com.exchange.core.settlement

import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator

/**
 * 한 주문의 모든 체결을 현재 값에서 순서대로 계산한다.
 * 작업용 값만 갱신하므로 실패해도 입력은 그대로이며, 부분 후보·외부 쓰기를 제공하지 않는다.
 */
class OrderSettlementCalculator(
    private val fillCalculator: OrderFillSettlementCalculator,
    reservationCalculator: OrderReservationCalculator,
    feeReserveCalculator: TradingFeeReserveCalculator,
    private val ledgerTransactions: SettlementLedgerTransactions,
) {
    private val validation = SettlementValidation(reservationCalculator, feeReserveCalculator)
    private val singleFill = SingleFillSettlement(fillCalculator, ledgerTransactions, validation)

    fun calculate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        executions: List<SettlementExecution>,
        reservations: List<OrderReservation>,
        balances: List<Balance>,
        makerMarkets: Map<TradingOrderKey, MarketDefinition> = emptyMap(),
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit = null)
        val trades = executions.toList()
        val initialReservations = uniqueIndex(reservations, ::TradingOrderKey)
        val initialBalances = uniqueIndex(balances) { TradingBalanceKey(it.userId, it.assetId) }
        return settle(order, market, trades, initialReservations, initialBalances, makerMarkets)
    }

    fun calculateForParticipants(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        fills: ParticipantFills,
        allowedImmediateLimit: TimeInForce? = null,
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit)
        return when (fills) {
            NoFills -> emptyCandidate(order, market)
            is DirectFill -> singleFill.calculateDirect(order, market, fills)
            is IndexedFills -> settle(order, market, fills.executions, fills.reservations, fills.balances, fills.makerMarkets)
        }
    }

    private fun settle(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        trades: List<SettlementExecution>,
        initialReservations: Map<TradingOrderKey, OrderReservation>,
        initialBalances: Map<TradingBalanceKey, Balance>,
        makerMarkets: Map<TradingOrderKey, MarketDefinition>,
    ): OrderSettlementCandidate {
        validation.validateExecutions(order, trades)
        if (trades.isEmpty()) return emptyCandidate(order, market)
        if (trades.size == 1) {
            return singleFill.calculateSingle(order, market, trades.single(), initialReservations, initialBalances, makerMarkets)
        }
        val settlement = MultiFillSettlement(market, initialReservations, initialBalances, validation, fillCalculator, ledgerTransactions)
        return settlement.calculate(order, trades, makerMarkets)
    }

    private fun emptyCandidate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
    ) = OrderSettlementCandidate(order, market, emptyList(), emptyList(), emptyList())

    fun validateReservation(
        market: MarketDefinition,
        reservation: OrderReservation,
    ) = validation.validateReservation(market, reservation)

    private fun <K, V> uniqueIndex(
        values: List<V>,
        key: (V) -> K,
    ): Map<K, V> {
        val result = HashMap.newHashMap<K, V>(values.size)
        for (value in values) {
            val previous = result.put(key(value), value)
            require(previous == null) { "duplicate settlement input key" }
        }
        return result
    }
}
