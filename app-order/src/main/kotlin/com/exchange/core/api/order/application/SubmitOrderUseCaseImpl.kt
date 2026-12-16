package com.exchange.core.api.order.application

import com.exchange.core.api.matching.application.MatchingCommandHandler
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition

/** 예약, 매칭 이벤트 저장, 체결별 정산은 각각 확정된다. 후속 정산이 실패해도 앞선 처리는 유지된다. */
class SubmitOrderUseCaseImpl(
    private val fundingService: OrderFundingService,
    private val matchingCoordinator: MatchingCommandHandler,
    private val tradeSettlementService: TradeSettlementService,
    private val market: MarketDefinition,
    private val feePolicySnapshot: TradingFeePolicySnapshot,
) : SubmitOrderUseCase {
    override fun submit(command: SubmitOrderCommand): List<MatchingEvent> {
        require(command.marketId == market.marketId) {
            "order market must match configured market"
        }

        require(command.orderType == OrderType.LIMIT) {
            "only LIMIT order is supported"
        }

        require(command.timeInForce == TimeInForce.GTC) {
            "only GTC order is supported"
        }

        return matchingCoordinator.process(
            command = command,
            beforeMatching = {
                fundingService.reserve(
                    market = market,
                    orderId = command.orderId,
                    userId = command.userId,
                    side = command.side,
                    limitPrice = requireNotNull(command.price),
                    quantity = requireNotNull(command.quantity),
                    feePolicySnapshot = feePolicySnapshot,
                )
            },
            afterMatching = { events ->
                events.forEach { event ->
                    if (event is TradeExecuted) {
                        tradeSettlementService.settle(
                            market = market,
                            trade = event,
                        )
                    }
                }
            },
        )
    }
}
