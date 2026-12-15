package com.exchange.core.trading.settlement

/** 원장 분개를 나중에 만들 때는 검증된 수수료와 함께 계산 근거도 남긴다. */
internal fun interface SingleFillProofRecorder {
    val deferLedger: Boolean get() = false

    fun record(
        fee: Long,
        ledger: ProvedSingleFillLedger?,
    )
}
