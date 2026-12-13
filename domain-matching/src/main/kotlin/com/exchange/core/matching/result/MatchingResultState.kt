package com.exchange.core.matching.result

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.result.MatchingResultValidator.exactAdd
import com.exchange.core.matching.result.MatchingResultValidator.requireResult
import java.util.Collections

/** 한 실행자가 소유하는 결과 등록 이력. 매칭 실행·자금 반영·I/O는 수행하지 않는다. */
class MatchingResultState {
    private data class CommandKey(
        val marketId: MarketId,
        val commandId: String,
    )

    private data class OrderKey(
        val marketId: MarketId,
        val orderId: OrderId,
    )

    private val records: MutableMap<CommandKey, MatchingCommandResult> = linkedMapOf()
    private val lastSequences: MutableMap<MarketId, Long> = linkedMapOf()
    private val submittedOrders = mutableSetOf<OrderKey>()
    private var planToken = Any()
    private var checkpointRestored = false

    /** 쓰기 도중 실패하면 일부만 바뀐 이력의 조회와 재전송을 차단한다. */
    var isBlocked: Boolean = false
        private set

    /** 과거 이력의 빈 구간을 채우지 않고 활성 최초 결과와 모든 시장의 최대 순번을 복원한다. */
    fun restoreActiveCheckpoint(
        lastEngineSequences: Map<MarketId, Long>,
        results: List<MatchingCommandResult>,
    ) {
        checkUsable()
        check(!checkpointRestored && records.isEmpty() && lastSequences.isEmpty() && submittedOrders.isEmpty()) {
            "matching result checkpoint requires an empty state"
        }
        val checkpoint = MatchingResultCheckpoint(lastEngineSequences, results)

        isBlocked = true
        for (result in checkpoint.results) {
            indexResult(CommandKey(result.command.marketId, result.commandId), result)
        }
        lastSequences.putAll(checkpoint.lastEngineSequences)
        planToken = Any()
        checkpointRestored = true
        isBlocked = false
    }

    /** 실제 쓰기 전의 전체 조건을 검사한다. 동일 결과의 재전송은 최초 등록 값을 반환한다. */
    fun validateRegistration(
        commandId: String,
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ): MatchingCommandResult {
        checkUsable()
        requireResult(commandId.isNotBlank(), "내부 명령 ID가 비어 있습니다")
        val candidate = MatchingCommandResult(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        findIdenticalResult(CommandKey(command.marketId, commandId), candidate)?.let { return it }

        MatchingResultValidator.validateCompleteEvents(
            command,
            expectedEventCount,
            firstEngineSequence,
            lastEngineSequence,
            candidate.events,
        )
        val expectedFirst = exactAdd(lastSequences[command.marketId] ?: 0L, 1)
        requireResult(firstEngineSequence == expectedFirst, "마켓의 다음 이벤트 순번과 다릅니다")
        val orderKey = (command as? SubmitOrderCommand)?.let { OrderKey(it.marketId, it.orderId) }
        if (orderKey != null && orderKey in submittedOrders) {
            throw MatchingResultException(MatchingResultException.Reason.DUPLICATE_SUBMIT, "이미 결과를 등록한 제출 주문입니다")
        }
        return candidate
    }

    /** 결과를 한 번 복사·검증한다. 준비만으로 이력이나 마켓 순번을 바꾸지 않는다. */
    fun prepareRegistration(
        commandId: String,
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ): PreparedMatchingRegistration {
        val result = validateRegistration(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        return PreparedMatchingRegistration(planToken, result.firstEngineSequence - 1, result)
    }

    /** 전체 검증 뒤 등록하며, 같은 키의 재전송은 현재의 다음 순번보다 먼저 대조한다. */
    fun register(
        commandId: String,
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ): MatchingCommandResult {
        val candidate = validateRegistration(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        val key = CommandKey(command.marketId, commandId)
        records[key]?.let { return it }
        return commit(candidate, key)
    }

    /** 불변 결과의 전체 검증은 재실행하지 않고 소유자·현재 순번·동일 키를 확인한 뒤 쓴다. */
    fun register(prepared: PreparedMatchingRegistration): MatchingCommandResult {
        checkUsable()
        require(prepared.belongsTo(planToken)) { "matching result registration belongs to another state" }
        val candidate = prepared.result
        val command = candidate.command
        val key = CommandKey(command.marketId, candidate.commandId)
        findIdenticalResult(key, candidate)?.let { return it }
        requireResult((lastSequences[command.marketId] ?: 0L) == prepared.baseSequence, "준비한 결과의 마켓 순번이 바뀌었습니다")

        return commit(candidate, key)
    }

    private fun findIdenticalResult(
        key: CommandKey,
        candidate: MatchingCommandResult,
    ): MatchingCommandResult? {
        val previous = records[key] ?: return null
        if (previous !== candidate && previous != candidate) {
            throw MatchingResultException(MatchingResultException.Reason.CONTENT_CONFLICT, "같은 명령의 결과 내용이 다릅니다")
        }
        return previous
    }

    private fun commit(
        candidate: MatchingCommandResult,
        key: CommandKey,
    ): MatchingCommandResult {
        isBlocked = true
        indexResult(key, candidate)
        lastSequences[candidate.command.marketId] = candidate.lastEngineSequence
        isBlocked = false
        return candidate
    }

    private fun indexResult(
        key: CommandKey,
        result: MatchingCommandResult,
    ) {
        records[key] = result
        val command = result.command
        if (command is SubmitOrderCommand) submittedOrders.add(OrderKey(command.marketId, command.orderId))
    }

    fun find(
        marketId: MarketId,
        commandId: String,
    ): MatchingCommandResult? {
        checkUsable()
        return records[CommandKey(marketId, commandId)]
    }

    /** 전체 이력을 복사하지 않고 해당 마켓의 마지막 등록 순번만 읽는다. */
    fun lastEngineSequence(marketId: MarketId): Long {
        checkUsable()
        return lastSequences[marketId] ?: 0L
    }

    /** 공통 소유자가 결과와 정확한 제출 주문 중복 방지 정보를 먼저 영속 보존해야 한다. */
    fun releaseHistory(
        marketId: MarketId,
        commandId: String,
        terminalOrderId: OrderId,
    ) {
        checkUsable()
        val key = CommandKey(marketId, commandId)
        val result = records[key] ?: return
        val command = result.command as? SubmitOrderCommand
        require(command?.orderId == terminalOrderId) { "history release does not match the submitted order" }
        val orderKey = OrderKey(marketId, terminalOrderId)

        isBlocked = true
        records.remove(key)
        submittedOrders.remove(orderKey)
        isBlocked = false
    }

    fun snapshot(): MatchingResultSnapshot {
        checkUsable()
        return MatchingResultSnapshot(
            Collections.unmodifiableList(records.values.toList()),
            Collections.unmodifiableMap(LinkedHashMap(lastSequences)),
        )
    }

    private fun checkUsable() = check(!isBlocked) { "반영 중 오류로 결과 등록 상태가 차단됐습니다" }
}
