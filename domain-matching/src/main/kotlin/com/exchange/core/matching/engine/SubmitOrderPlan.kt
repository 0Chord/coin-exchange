package com.exchange.core.matching.engine

import com.exchange.core.common.Quantity
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.result.MatchingResultValidator
import java.util.Collections

/**
 * 엔진이 발급한 새 주문의 매칭 후보. 생성만으로 주문장·ID·순번을 소비하지 않는다.
 *
 * [events]는 아직 반영하지 않은 결과다. 발급한 엔진의 같은 마켓 상태에서만 적용할 수
 * 있으며, 가변 주문 참조나 수정 가능한 목록은 보관하지 않는다. 전송·복구 포맷이 아니다.
 */
class SubmitOrderPlan internal constructor(
    private val engineToken: Any,
    internal val baseSequence: Long,
    val command: SubmitOrderCommand,
    fills: List<MakerFill>,
    internal val restingQuantity: Quantity,
    events: List<MatchingEvent>,
) {
    val fills: List<MakerFill> = immutableSnapshot(fills)
    val events: List<MatchingEvent> = immutableSnapshot(events)
    val firstEngineSequence: Long get() = events.first().engineSequence
    val lastEngineSequence: Long get() = events.last().engineSequence

    internal fun belongsTo(token: Any): Boolean = engineToken === token

    internal fun eventSequenceAt(index: Int): Long = Math.addExact(baseSequence, index.toLong() + 1)

    /** 계획에서 복사본을 만들지 않고 호출자가 보관한 원본 명령과 이벤트를 대조한다. */
    fun validateCompleteResult(
        commandId: String,
        command: MatchingCommand,
    ) = MatchingResultValidator.validatePlanResult(commandId, command, events)
}

private fun <T : Any> immutableSnapshot(items: List<T>): List<T> =
    when (items.size) {
        0 -> java.util.List.of()
        1 -> java.util.List.of(items[0])
        2 -> java.util.List.of(items[0], items[1])
        else -> Collections.unmodifiableList(ArrayList(items))
    }
