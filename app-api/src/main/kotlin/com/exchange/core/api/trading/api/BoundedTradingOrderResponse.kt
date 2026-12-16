package com.exchange.core.api.trading.api

/** 전달 결과를 알 수 없어도 token은 그대로 반환한다. */
data class BoundedTradingOrderResponse(
    val status: String,
    val userId: String,
    val channel: Int,
    val epoch: Long?,
    val sequence: Long? = null,
    val marketId: String? = null,
    val orderId: String? = null,
    val admissionSequence: Long? = null,
    val marketAdmissionSequence: Long? = null,
    val reason: String? = null,
    val retiredThrough: Long? = null,
    val appliedLogPosition: Long? = null,
    val protection: String = "LOCAL_QUORUM",
)
