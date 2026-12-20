package com.exchange.core.api.trading.infrastructure.aeron

internal class BoundedResponseUnconfirmedException(
    val transportAccepted: Boolean,
) : IllegalStateException("bounded request result is unconfirmed; retry the same token and body")
