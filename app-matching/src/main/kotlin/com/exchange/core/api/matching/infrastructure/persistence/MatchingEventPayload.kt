package com.exchange.core.api.matching.infrastructure.persistence

/** 매칭 이벤트의 JSON 저장 형식. [type]이 정하는 필드에만 값을 넣는다. */
data class MatchingEventPayload(
    val type: MatchingEventType,
    val marketId: String,
    val engineSequence: Long,
    val makerOrderId: String? = null,
    val takerOrderId: String? = null,
    val orderId: String? = null,
    val userId: String? = null,
    val makerUserId: String? = null,
    val takerUserId: String? = null,
    val side: String? = null,
    val price: Long? = null,
    val quantity: Long? = null,
    val remainingQuantity: Long? = null,
    val reason: String? = null,
    val executedQuoteAmount: Long? = null,
    val actualFee: Long? = null,
    val unusedQuoteBudget: Long? = null,
    val referencePrice: Long? = null,
)
