package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation

/** 서로 다른 사용자의 단일 체결. 보유·수취 잔고 네 개만 직접 조회한다. */
class DirectFill(
    val execution: SettlementExecution,
    val maker: OrderReservation,
    val taker: OrderReservation,
    val expectedTakerFee: Amount? = null,
    val ledgerMode: SingleFillLedgerMode = SingleFillLedgerMode.MATERIALIZE,
    val makerMarket: MarketDefinition? = null,
    val balances: SettlementBalanceLookup,
) : ParticipantFills()
