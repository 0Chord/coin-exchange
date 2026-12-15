package com.exchange.core.trading.settlement

import com.exchange.core.common.Amount
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey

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
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit = null)
        val trades = executions.toList()
        val initialReservations = uniqueIndex(reservations, ::orderKeyOf)
        val initialBalances = uniqueIndex(balances) { TradingBalanceKey(it.userId, it.assetId) }
        return settle(order, market, trades, initialReservations, initialBalances)
    }

    /** 자금 소유 스레드가 만든 체결 목록과 주문 색인이다. 전체 잔고에서 참여자만 읽는다. */
    internal fun calculateForParticipants(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        executions: List<SettlementExecution>,
        reservations: Map<TradingOrderKey, OrderReservation>,
        balances: Map<TradingBalanceKey, Balance>,
        allowedImmediateLimit: TimeInForce?,
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit)
        return settle(order, market, executions, reservations, balances)
    }

    private fun settle(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        trades: List<SettlementExecution>,
        initialReservations: Map<TradingOrderKey, OrderReservation>,
        initialBalances: Map<TradingBalanceKey, Balance>,
    ): OrderSettlementCandidate {
        validation.validateExecutions(order, trades)
        if (trades.isEmpty()) return emptyCandidate(order, market)
        if (trades.size == 1) return singleFill.calculateSingle(order, market, trades.single(), initialReservations, initialBalances)
        val settlement = MultiFillSettlement(market, initialReservations, initialBalances, validation, fillCalculator, ledgerTransactions)
        return settlement.calculate(order, trades)
    }

    /** bounded 소유자가 해당 예약 하나와 현재 잔고 키 두 개를 이미 검사한 상태다. */
    internal fun calculateEmpty(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        allowedImmediateLimit: TimeInForce? = null,
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit)
        return emptyCandidate(order, market)
    }

    private fun emptyCandidate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
    ) = OrderSettlementCandidate(order, market, emptyList(), emptyList(), emptyList())

    /** 자금 소유자에서 조회한 두 주문과 서로 겹치지 않는 네 잔고로 단일 체결을 계산한다. */
    internal fun calculateSingleFill(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        trade: SettlementExecution,
        maker: OrderReservation,
        taker: OrderReservation,
        proof: SingleFillProofRecorder? = null,
        expectedTakerFee: Amount? = null,
        allowedImmediateLimit: TimeInForce? = null,
        balances: SettlementBalanceLookup,
    ): OrderSettlementCandidate =
        singleFill.calculateSingleFill(
            order,
            market,
            trade,
            maker,
            taker,
            proof,
            expectedTakerFee,
            allowedImmediateLimit,
            balances,
        )

    internal fun validateReservation(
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
