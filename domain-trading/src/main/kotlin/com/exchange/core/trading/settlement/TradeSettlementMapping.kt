package com.exchange.core.trading.settlement

import com.exchange.core.matching.event.TradeExecuted
import java.time.Instant

internal fun TradeExecuted.toSettlement(
    occurredAt: Instant,
    ledgerTransactionId: String = settlementTransactionId(marketId, engineSequence),
) = SettlementExecution(
    marketId,
    engineSequence,
    makerOrderId,
    takerOrderId,
    makerUserId,
    takerUserId,
    side,
    price,
    quantity,
    ledgerTransactionId,
    occurredAt,
)
