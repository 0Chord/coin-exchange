package com.exchange.core.trading.history

import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.ledger.transaction.LedgerTransaction

/** 최초 지급 원본·결과와 실제 OPENING. 현재 잔고는 별도의 balances에서 관찰한다. */
class BalancePreparationRecord internal constructor(
    val result: OpeningBalanceResult,
    val transaction: LedgerTransaction,
)
