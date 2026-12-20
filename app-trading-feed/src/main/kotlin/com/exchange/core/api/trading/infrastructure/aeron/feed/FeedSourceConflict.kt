package com.exchange.core.api.trading.infrastructure.aeron.feed

internal class FeedSourceConflict(
    message: String,
) : RuntimeException(message)
