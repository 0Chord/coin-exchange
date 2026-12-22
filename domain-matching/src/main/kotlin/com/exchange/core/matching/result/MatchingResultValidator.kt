package com.exchange.core.matching.result

import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.OrderType

/** 명령과 이벤트만으로 순번의 연속성, 수량·예산 보존과 체결 가격을 검증한다. */
object MatchingResultValidator {
    /** 모듈 내부 전용 결과 생성자를 공개하지 않고 임시 결과를 검사한다. */
    fun validateCompleteResult(
        commandId: String,
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateCompleteResult(
            MatchingCommandResult(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events),
        )
    }

    /** 완전성만 검증하며, 명령·결과·중복 식별자는 보관하지 않는다. */
    fun validateCompleteResult(result: MatchingCommandResult) {
        requireCommandId(result.commandId)
        validateCompleteEvents(
            result.command,
            result.expectedEventCount,
            result.firstEngineSequence,
            result.lastEngineSequence,
            result.events,
        )
    }

    internal fun validatePlanResult(
        commandId: String,
        command: MatchingCommand,
        events: List<MatchingEvent>,
    ) {
        requireCommandId(commandId)
        validateCompleteEvents(command, events.size, events.first().engineSequence, events.last().engineSequence, events)
    }

    /** 검증 중 내용이 바뀌지 않는 이벤트 목록을 복사 없이 검사한다. */
    fun validateCompleteEvents(
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateEventSequence(command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        when (command) {
            is SubmitOrderCommand -> {
                if (command.orderType == OrderType.MARKET) {
                    MarketOrderResultValidator.validate(command, events)
                } else {
                    LimitOrderResultValidator.validate(command, events)
                }
            }

            is CancelOrderCommand -> {
                validateCancel(command, events)
            }
        }
    }

    internal fun validateMarketEvents(
        command: SubmitOrderCommand,
        marketOrder: ValidatedMarketOrder,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateEventSequence(command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        MarketOrderResultValidator.validate(command, events, marketOrder)
    }

    private fun validateEventSequence(
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        requireResult(expectedEventCount > 0 && events.size == expectedEventCount, "전체 이벤트 개수가 다릅니다")
        requireResult(firstEngineSequence > 0 && lastEngineSequence >= firstEngineSequence, "이벤트 순번 범위가 잘못됐습니다")
        requireResult(
            exactAdd(firstEngineSequence, expectedEventCount.toLong() - 1) == lastEngineSequence,
            "이벤트 개수와 순번 범위가 다릅니다",
        )
        events.forEachIndexed { index, event ->
            requireResult(event.marketId == command.marketId, "다른 마켓의 이벤트입니다")
            requireResult(event.engineSequence == exactAdd(firstEngineSequence, index.toLong()), "이벤트 순서가 연속되지 않습니다")
        }
    }

    private fun validateCancel(
        command: CancelOrderCommand,
        events: List<MatchingEvent>,
    ) {
        requireResult(events.size == 1, "취소 결과는 이벤트 한 개여야 합니다")
        when (val event = events.single()) {
            is OrderCancelled -> {
                requireResult(
                    event.orderId == command.orderId && event.userId == command.userId && event.remainingQuantity.value > 0,
                    "취소 성공 결과가 원본 요청과 다릅니다",
                )
            }

            is OrderCancelRejected -> {
                requireResult(
                    event.orderId == command.orderId && event.userId == command.userId && event.reason.isNotBlank(),
                    "취소 거절 결과가 원본 요청과 다릅니다",
                )
            }

            else -> {
                invalidResult("취소 결과에 제출 이벤트가 포함됐습니다")
            }
        }
    }
}
