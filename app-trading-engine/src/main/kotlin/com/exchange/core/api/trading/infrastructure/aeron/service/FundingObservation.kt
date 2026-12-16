package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.request.execution.ExecutionReceipt
import com.exchange.core.trading.runtime.TradingSnapshot

/** 서비스 스레드가 완성한 값만 외부에 공개한다. 영구 Aeron Snapshot과는 다르다. */
data class FundingObservation(
    val position: Long,
    /** 명시적 상태 관찰에서만 채운다. 일반 명령의 관찰은 누적 상태를 복사하지 않는다. */
    val snapshot: TradingSnapshot?,
    val result: DevelopmentBalanceResultPayload?,
    val failure: String? = null,
    val malformedMessages: Long = 0,
    val replyAttempts: Int = 0,
    val replyStatus: String? = null,
    val blocked: Boolean = false,
    val admissionResult: AdmissionResultPayload? = null,
    val appliedRole: String? = null,
    val executionSequence: Long? = null,
    val executionCompletion: TradingCompletion? = null,
    val compactExecution: ExecutionReceipt? = null,
)
