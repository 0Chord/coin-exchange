package com.exchange.core.api.ledger.stream.application.port

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition

/** 한 자금 출처에 대해 발행 권한을 얻은 동안 사용한다. */
interface FundsLedgerPublisher : AutoCloseable {
    /** 외부에 확정된 마지막 위치. 빈 이력으로 시작해도 안전할 때만 null을 반환한다. */
    fun resumePosition(): LedgerPublicationPosition?

    /** 연속된 프레임의 분개 전체와 마지막 위치를 함께 확정한다. 권한을 잃거나 확정 여부가 불분명하면 예외를 던진다. */
    fun publish(frames: List<LedgerPublicationFrame>)
}
