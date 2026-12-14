package com.exchange.core.trading.settlement

import com.exchange.core.common.Amount
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan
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
    ): OrderSettlementCandidate = calculate(order, market, executions, reservations, balances, allowedImmediateLimit = null)

    internal fun calculate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        executions: List<SettlementExecution>,
        reservations: List<OrderReservation>,
        balances: List<Balance>,
        allowedImmediateLimit: TimeInForce?,
    ): OrderSettlementCandidate {
        validation.validateOrder(order, market, allowedImmediateLimit)
        val trades = executions.toList()
        val initialReservations = uniqueIndex(reservations) { orderKeyOf(it) }
        val initialBalances = uniqueIndex(balances) { TradingBalanceKey(it.userId, it.assetId) }
        validation.validateExecutions(order, trades)
        if (trades.isEmpty()) return emptyCandidate(order, market)
        if (trades.size == 1) return singleFill.calculateSingle(order, market, trades.single(), initialReservations, initialBalances)

        val orderKeys = linkedSetOf<TradingOrderKey>()
        trades.forEach {
            orderKeys.add(TradingOrderKey(market.marketId, it.makerOrderId))
            orderKeys.add(TradingOrderKey(market.marketId, it.takerOrderId))
        }
        val workingReservations = linkedMapOf<TradingOrderKey, OrderReservation>()
        val outstanding = linkedMapOf<TradingBalanceKey, Long>()
        for (key in orderKeys) {
            val reservation = requireNotNull(initialReservations[key]) { "settlement reservation is missing" }
            validation.validateInitialReservation(market, reservation)
            require(reservation.status == OrderReservationStatus.ACTIVE) { "settlement reservation must be active" }
            workingReservations[key] = reservation
            val balanceKey = balanceKeyOf(reservation)
            outstanding[balanceKey] = Math.addExact(outstanding[balanceKey] ?: 0, reservation.remainingAmount.value)
        }
        validation.validateOriginal(order, workingReservations.getValue(TradingOrderKey(market.marketId, order.orderId)))
        val workingBalances = initialBalances.toMutableMap()
        val unrelatedHold =
            outstanding.mapValues { (key, amount) ->
                validation.unrelatedHoldAt(balanceAt(initialBalances, key), amount)
            }
        val changedBalances = linkedSetOf<TradingBalanceKey>()

        fun updateBalance(
            key: TradingBalanceKey,
            update: (Balance) -> Balance,
        ) {
            val previous = balanceAt(workingBalances, key)
            workingBalances[key] = update(previous)
            changedBalances.add(key)
        }

        fun accumulate(
            reservation: OrderReservation,
            plan: OrderFillSettlementPlan,
        ) {
            val next = validation.validatePlan(market, reservation, plan)
            val key = balanceKeyOf(reservation)
            updateBalance(key) { applySettlementHold(it, plan) }
            if (!plan.creditAmount.isZero()) {
                updateBalance(TradingBalanceKey(reservation.userId, plan.creditAssetId)) { it.credit(plan.creditAmount) }
            }
            workingReservations[orderKeyOf(reservation)] = next
            val remaining = Math.subtractExact(outstanding.getValue(key), plan.reservedAmountToReduce.value)
            outstanding[key] = remaining
            require(balanceAt(workingBalances, key).hold.value == Math.addExact(remaining, unrelatedHold.getValue(key))) {
                "settlement must preserve unrelated hold"
            }
        }

        val settlements = mutableListOf<FillSettlement>()
        for (trade in trades) {
            val maker = workingReservations.getValue(TradingOrderKey(market.marketId, trade.makerOrderId))
            val taker = workingReservations.getValue(TradingOrderKey(market.marketId, trade.takerOrderId))
            validation.validateTrade(trade, maker, taker)
            val makerPlan = fillCalculator.calculate(market, maker, trade.price, trade.quantity, LiquidityRole.MAKER)
            val takerPlan = fillCalculator.calculate(market, taker, trade.price, trade.quantity, LiquidityRole.TAKER)
            accumulate(maker, makerPlan)
            accumulate(taker, takerPlan)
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
            settlements += FillSettlement(trade, makerPlan, takerPlan, transaction)
        }
        return OrderSettlementCandidate(
            order,
            market,
            settlements,
            changedBalances.mapNotNull { key ->
                val previous = balanceAt(initialBalances, key)
                val next = workingBalances.getValue(key)
                if (previous == next) null else BalanceChange(previous, next)
            },
            orderKeys.map {
                ReservationChange(
                    initialReservations.getValue(it),
                    workingReservations.getValue(it),
                )
            },
        )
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
        val result = linkedMapOf<K, V>()
        for (value in values) {
            val previous = result.put(key(value), value)
            require(previous == null) { "duplicate settlement input key" }
        }
        return result
    }
}
