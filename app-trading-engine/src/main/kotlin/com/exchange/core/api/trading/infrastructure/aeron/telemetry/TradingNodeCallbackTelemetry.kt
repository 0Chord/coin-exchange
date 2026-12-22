package com.exchange.core.api.trading.infrastructure.aeron.telemetry

/** 이 record의 모든 시간은 한 노드 JVM 안의 경과다. publication position과 cluster log position은 별개다. */
data class TradingNodeCallbackTelemetry(
    val kind: TradingNodeCallbackKind,
    val userId: String?,
    val requestId: String?,
    val admissionSequence: Long?,
    val logPosition: Long,
    val role: String,
    val phaseDurationsNs: LongArray,
    val executionOfferAttempts: Int,
    val executionBackPressured: Int,
    val executionAdminActions: Int,
    val executionOfferPosition: Long?,
    val replyAttempts: Int,
    val replyBackPressured: Int,
    val replyAdminActions: Int,
    val replyOfferPosition: Long?,
    val replyStatus: String?,
    val failed: Boolean,
    val timingErrors: Int,
    /** 같은 노드 CnC frame(originNs + elapsedNs)과만 연결한다. JVM 간 지연 계산용이 아니다. */
    val callbackStartedNs: Long? = null,
    val callbackCompletedNs: Long? = null,
)
