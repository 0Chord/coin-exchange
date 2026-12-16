package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.trading.funding.state.FundsArchiveFacts

/** 복원 전용 재생과 운영 중 기록을 구분해, 재생된 주문이 매칭으로 다시 전송되지 않도록 한다. */
class FundsArchiveCapture private constructor(
    internal val facts: FundsArchiveFacts,
    internal val liveDispatch: Boolean,
) {
    companion object {
        fun archiveOnly(facts: FundsArchiveFacts): FundsArchiveCapture = FundsArchiveCapture(facts, false)

        fun withLiveDispatch(facts: FundsArchiveFacts): FundsArchiveCapture = FundsArchiveCapture(facts, true)
    }
}
