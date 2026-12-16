package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource

internal data class KafkaStart(
    val source: LedgerIngestionSource,
    val offset: Long,
)
