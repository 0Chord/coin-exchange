package com.exchange.core.api.order.application

import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MatchingEvent

/** 단일 프로세스에서 지정가 GTC 주문을 예약하고 매칭과 정산을 요청한다. */
interface SubmitOrderUseCase {
    /** 예약 후 응답이 끊겨도 매칭 여부가 확정되지 않은 자금을 임의로 반환하지 않는다. */
    fun submit(command: SubmitOrderCommand): List<MatchingEvent>
}
