package com.exchange.core.api.ledger.stream.application.model

data class LedgerIngestionSource(
    val clusterId: String,
    val topic: String,
    val topicId: String,
    val partition: Int,
)
