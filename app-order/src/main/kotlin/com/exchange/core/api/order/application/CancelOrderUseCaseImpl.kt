package com.exchange.core.api.order.application

import com.exchange.core.api.matching.application.MatchingCommandHandler
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelled

/** 같은 마켓의 다음 명령은 취소 이벤트 저장과 예약 반환이 끝난 뒤 실행한다. */
class CancelOrderUseCaseImpl(
    private val matchingCoordinator: MatchingCommandHandler,
    private val reservationReleaseService: OrderReservationReleaseService,
) : CancelOrderUseCase {
    override fun cancel(command: CancelOrderCommand): List<MatchingEvent> =
        matchingCoordinator.process(
            command = command,
            afterMatching = { events ->
                for (event in events) {
                    if (event is OrderCancelled) {
                        reservationReleaseService.release(
                            marketId = event.marketId,
                            orderId = event.orderId,
                        )
                    }
                }
            },
        )
}
