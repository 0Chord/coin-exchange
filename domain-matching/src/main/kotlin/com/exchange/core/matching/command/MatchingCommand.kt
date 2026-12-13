package com.exchange.core.matching.command

import com.exchange.core.common.MarketId

/**
 * 매칭 엔진에 넣는 입력.
 *
 * 외부 요청을 그대로 처리하지 않고 command로 바꿔 넣으면,
 * 엔진은 API, DB, Kafka를 몰라도 순수하게 주문 처리만 할 수 있다.
 */
sealed interface MatchingCommand {
    /**
     * command가 적용될 마켓.
     */
    val marketId: MarketId
}
