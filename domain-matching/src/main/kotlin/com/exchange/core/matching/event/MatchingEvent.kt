package com.exchange.core.matching.event

import com.exchange.core.common.MarketId

/**
 * 매칭 엔진 처리 결과.
 *
 * command는 엔진에 넣는 입력이고, event는 엔진이 실제로 만든 결과다.
 */
sealed interface MatchingEvent {
    /**
     * event가 발생한 마켓.
     */
    val marketId: MarketId

    /**
     * market 안에서 증가하는 event 순번.
     *
     * 같은 command 순서라면 같은 event 순서가 나와야 하므로
     * 결정성 테스트에서 중요한 값이다.
     */
    val engineSequence: Long
}
