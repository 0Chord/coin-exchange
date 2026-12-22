package com.exchange.core.trading.runtime

import com.exchange.core.common.UserId

internal data class AdmissionRequestKey(
    val userId: UserId,
    val requestId: String,
)
