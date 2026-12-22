package com.exchange.core.api.trading.infrastructure.aeron.feed

class OrderQuerySourceUnconfirmedException(
    val transportAccepted: Boolean,
) : IllegalStateException("query source request result is unconfirmed")
