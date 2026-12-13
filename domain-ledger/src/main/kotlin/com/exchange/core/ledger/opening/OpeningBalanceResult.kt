package com.exchange.core.ledger.opening

import java.time.Instant

/** 현재 잔고를 섞지 않은 원본 준비 결과. 재호출에도 최초 원장 ID·시각을 유지한다. */
data class OpeningBalanceResult(
    val opening: OpeningBalance,
    val ledgerTransactionId: String,
    val occurredAt: Instant,
    val alreadyPrepared: Boolean,
)
