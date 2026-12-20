package com.exchange.core.api.order.application.model

/** HTTP·wire codec과 무관하게 엔진 결과와 전달의 불확실성을 나타낸다. */
data class BoundedTradingResult(
    val code: String,
    val admissionCode: String? = null,
    val orderId: String? = null,
    val admissionSequence: Long? = null,
    val marketAdmissionSequence: Long? = null,
    val reason: String? = null,
    val epoch: Long? = null,
    val retiredThrough: Long? = null,
    val appliedLogPosition: Long? = null,
    val protection: String,
    val failureCode: String? = null,
    val possiblySubmitted: Boolean = false,
    val cancellationCode: String? = null,
    val cancelId: String? = null,
    val policyVersion: Long? = null,
    val marketRevision: Long? = null,
    val memberRevision: Long? = null,
    val policyConfigurationVersion: Long? = null,
)
