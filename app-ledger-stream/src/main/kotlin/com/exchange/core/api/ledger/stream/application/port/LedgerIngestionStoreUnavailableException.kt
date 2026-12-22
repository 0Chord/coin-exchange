package com.exchange.core.api.ledger.stream.application.port

class LedgerIngestionStoreUnavailableException(
    message: String,
    cause: Throwable,
) : RuntimeException(message, cause)
