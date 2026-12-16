package com.exchange.core.api.trading.infrastructure.history.storage

/** 한 전이에서 기록할 데이터, 보조 인덱스, 마지막 순번을 한 묶음으로 발행한다. */
internal class HistoryWrite(
    val ordinal: Long,
    val puts: List<HistoryPut>,
    val bytes: Long,
)
