package com.exchange.core.api.order.application

import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.event.MatchingEvent

/** 취소가 확정된 주문만 남은 거래 대금과 수수료 예약을 해제한다. */
interface CancelOrderUseCase {
    fun cancel(command: CancelOrderCommand): List<MatchingEvent>
}
