package com.exchange.core.trading.runtime

import com.exchange.core.trading.request.execution.TradingExecutionPhase

/**
 * 실행 단계의 선택적 관측 경계다. 시간·저장·집계는 호출자가 소유하며 도메인 상태에는 보관하지 않는다.
 * 콜백 실패는 거래 결과와 차단 판정에 영향을 주지 않는다. 관측자는 실행 상태를 변경하지 않아야 한다.
 */
interface TradingExecutionObserver {
    fun onPhaseStarted(
        admissionSequence: Long,
        phase: TradingExecutionPhase,
    ) {}

    fun onPhaseCompleted(
        admissionSequence: Long,
        phase: TradingExecutionPhase,
        failure: Throwable?,
    ) {}

    companion object {
        val NONE: TradingExecutionObserver = object : TradingExecutionObserver {}
    }
}
