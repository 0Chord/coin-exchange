package com.exchange.core.api.trading.infrastructure.aeron.transport

class SplitOrderDeliveryUnconfirmedException(
    val transportAccepted: Boolean,
) : IllegalStateException("split request result is unconfirmed; retain the same business identity")
