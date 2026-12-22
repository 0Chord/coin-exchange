package com.exchange.core.settlement

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation

/** 같은 사용자의 두 주문이나 여러 체결은 공통 잔고를 한 번에 계산한다. */
class IndexedFills(
    val executions: List<SettlementExecution>,
    val reservations: Map<TradingOrderKey, OrderReservation>,
    val balances: Map<TradingBalanceKey, Balance>,
    val makerMarkets: Map<TradingOrderKey, MarketDefinition> = emptyMap(),
) : ParticipantFills()
