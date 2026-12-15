package com.exchange.core.trading.settlement

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan

/** 단일 체결의 원장 생성을 미룰 때 보존하는 검증된 정산 계획. */
class ProvedSingleFillLedger internal constructor(
    private val calculator: SettlementLedgerTransactions,
    private val market: MarketDefinition,
    private val trade: SettlementExecution,
    private val maker: OrderReservation,
    private val makerPlan: OrderFillSettlementPlan,
    private val taker: OrderReservation,
    private val takerPlan: OrderFillSettlementPlan,
) {
    fun materialize(): LedgerTransaction =
        calculator.create(market, trade.engineSequence, maker, makerPlan, taker, takerPlan, trade.ledgerTransactionId, trade.occurredAt)
}
