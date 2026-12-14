package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.trading.runtime.OrderAdmissionState
import com.exchange.core.trading.runtime.TradingState

internal fun TradingState.admissionOwnerForTest(): OrderAdmissionState =
    TradingState::class.java
        .getDeclaredField("admission")
        .apply { isAccessible = true }
        .get(this) as OrderAdmissionState

internal fun OrderAdmissionState.admissionBookForTest(): Any =
    OrderAdmissionState::class.java
        .getDeclaredField("book")
        .apply { isAccessible = true }
        .get(this)
