package com.exchange.core.settlement

class SingleFillProof internal constructor(
    val fee: Long,
    val deferredLedger: ProvedSingleFillLedger?,
)
