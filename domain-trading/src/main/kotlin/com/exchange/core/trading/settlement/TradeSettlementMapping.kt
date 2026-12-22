package com.exchange.core.trading.settlement

import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.settlement.SettlementExecution
import java.time.Instant

internal fun settlementExecution(
    trade: TradeExecuted,
    occurredAt: Instant,
    ledgerTransactionId: String = settlementTransactionId(trade.marketId, trade.engineSequence),
) = SettlementExecution(
    trade.marketId,
    trade.engineSequence,
    trade.makerOrderId,
    trade.takerOrderId,
    trade.makerUserId,
    trade.takerUserId,
    trade.side,
    trade.price,
    trade.quantity,
    ledgerTransactionId,
    occurredAt,
)
