package com.exchange.core.api.matching.application

import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.event.MatchingEvent

interface MatchingCommandHandler {
    /**
     * 같은 마켓의 사전 작업, 매칭, 이벤트 발행과 후속 작업을 순서대로 실행한다.
     * 호출자의 대기 시간이 3초를 넘더라도 이미 맡긴 작업은 취소되지 않는다.
     */
    fun process(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)? = null,
        afterMatching: (List<MatchingEvent>) -> Unit = {},
    ): List<MatchingEvent>
}
