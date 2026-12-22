package com.exchange.core.trading.request.inbox

enum class InboxRejection {
    UNKNOWN_CHANNEL,
    FENCED_EPOCH,
    UNISSUED_EPOCH,
    RETIRED_UNAVAILABLE,
    REQUEST_CONTENT_CONFLICT,
    RETRYABLE_CAPACITY,
    INVALID_IDENTIFIER,
}
