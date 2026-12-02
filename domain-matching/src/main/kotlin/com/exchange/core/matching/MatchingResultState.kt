package com.exchange.core.matching

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.calculateMarketOrderFee
import com.exchange.core.order.calculateQuoteAmount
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

    /** 과거 이력의 빈 구간을 채우지 않고 활성 최초 결과와 모든 시장의 최대 순번을 복원한다. */
    fun restoreActiveCheckpoint(
        lastEngineSequences: Map<MarketId, Long>,
        results: List<MatchingCommandResult>,
    ) {
        checkUsable()
        check(!checkpointRestored && records.isEmpty() && lastSequences.isEmpty() && submittedOrders.isEmpty()) {
            "matching result checkpoint requires an empty state"
        }
        require(lastEngineSequences.values.all { it > 0 }) { "checkpoint result sequences must be positive" }
        val restored = linkedMapOf<CommandKey, MatchingCommandResult>()
        val orders = hashSetOf<OrderKey>()
        val ranges = hashMapOf<MarketId, MutableList<MatchingCommandResult>>()
        for (result in results) {
            validateHistoricalResult(result)
            val command = result.command
            require(result.lastEngineSequence <= (lastEngineSequences[command.marketId] ?: 0L)) {
                "checkpoint result exceeds market sequence"
            }
            require(restored.put(CommandKey(command.marketId, result.commandId), result) == null) { "duplicate checkpoint result" }
            require(command is SubmitOrderCommand && orders.add(OrderKey(command.marketId, command.orderId))) {
                "checkpoint must contain distinct active submit results"
            }
            ranges.getOrPut(command.marketId) { mutableListOf() }.add(result)
        }
        for (marketResults in ranges.values) {
            var last = 0L
            for (result in marketResults.sortedBy { it.firstEngineSequence }) {
                require(result.firstEngineSequence > last) { "checkpoint result sequence ranges overlap" }
                last = result.lastEngineSequence
            }
        }
        isBlocked = true
        records.putAll(restored)
        lastSequences.putAll(lastEngineSequences)
        submittedOrders.addAll(orders)
        planToken = Any()
        checkpointRestored = true
        isBlocked = false
    }

    /** 검증을 마친 불변 결과. 발급한 상태의 같은 마켓 순번에서만 처음 등록할 수 있다. */
    class PreparedRegistration internal constructor(
        private val ownerToken: Any,
        internal val baseSequence: Long,
        internal val result: MatchingCommandResult,
    ) {
        internal fun belongsTo(token: Any): Boolean = ownerToken === token
    }

    /** 반영 중 오류 뒤에는 같은 결과의 재전송과 정상 조회도 차단한다. */
    var isBlocked: Boolean = false
        private set

    @ConsistentCopyVisibility
    data class Snapshot internal constructor(
        val results: List<MatchingCommandResult>,
        val lastEngineSequences: Map<MarketId, Long>,
    )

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
        val key = CommandKey(command.marketId, commandId)
        val previous = records[key]
        if (previous != null) {
            if (previous != candidate) {
                throw MatchingResultException(MatchingResultException.Reason.CONTENT_CONFLICT, "같은 명령의 결과 내용이 다릅니다")
            }
            return previous
        }

        validate(candidate)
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
    ): PreparedRegistration {
        val result = validateRegistration(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        return PreparedRegistration(planToken, result.firstEngineSequence - 1, result)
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
    fun register(prepared: PreparedRegistration): MatchingCommandResult {
        checkUsable()
        require(prepared.belongsTo(planToken)) { "matching result registration belongs to another state" }
        val candidate = prepared.result
        val command = candidate.command
        val key = CommandKey(command.marketId, candidate.commandId)
        val previous = records[key]
        if (previous != null) {
            if (previous !== candidate && previous != candidate) {
                throw MatchingResultException(MatchingResultException.Reason.CONTENT_CONFLICT, "같은 명령의 결과 내용이 다릅니다")
            }
            return previous
        }
        requireResult((lastSequences[command.marketId] ?: 0L) == prepared.baseSequence, "준비한 결과의 마켓 순번이 바뀌었습니다")

        return commit(candidate, key)
    }

    private fun commit(
        candidate: MatchingCommandResult,
        key: CommandKey,
    ): MatchingCommandResult {
        val command = candidate.command
        val orderKey = (command as? SubmitOrderCommand)?.let { OrderKey(it.marketId, it.orderId) }

        // SQL 롤백 대신, 어느 쓰기에서든 실패하면 차단 상태를 남긴다.
        isBlocked = true
        records[key] = candidate
        lastSequences[command.marketId] = candidate.lastEngineSequence
        if (orderKey != null) submittedOrders.add(orderKey)
        isBlocked = false
        return candidate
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
        records.remove(key)
        submittedOrders.remove(OrderKey(marketId, terminalOrderId))
    }

    fun snapshot(): Snapshot {
        checkUsable()
        return Snapshot(
            Collections.unmodifiableList(records.values.toList()),
            Collections.unmodifiableMap(LinkedHashMap(lastSequences)),
        )
    }

    internal fun validateHistoricalResult(result: MatchingCommandResult) = validateCompleteResult(result)

    private fun checkUsable() = check(!isBlocked) { "반영 중 오류로 결과 등록 상태가 차단됐습니다" }

    companion object {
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
            requireResult(result.commandId.isNotBlank(), "내부 명령 ID가 비어 있습니다")
            validate(result)
        }

        /** 계획은 이미 이벤트의 불변 복사본을 소유하므로 원본 명령과 대조해 검증한다. */
        fun validateCompleteResult(
            commandId: String,
            command: MatchingCommand,
            plan: SubmitOrderPlan,
        ) {
            requireResult(commandId.isNotBlank(), "내부 명령 ID가 비어 있습니다")
            validateCompleteEvents(command, plan.events.size, plan.firstEngineSequence, plan.lastEngineSequence, plan.events)
        }

        private fun validate(result: MatchingCommandResult) =
            validateCompleteEvents(
                result.command,
                result.expectedEventCount,
                result.firstEngineSequence,
                result.lastEngineSequence,
                result.events,
            )

        /** 검증 중 내용이 바뀌지 않는 이벤트 목록을 복사 없이 검사한다. */
        fun validateCompleteEvents(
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
            when (command) {
                is SubmitOrderCommand -> validateSubmit(command, events)
                is CancelOrderCommand -> validateCancel(command, events)
            }
        }

        private fun validateSubmit(
            command: SubmitOrderCommand,
            events: List<MatchingEvent>,
        ) {
            if (command.orderType == OrderType.MARKET) {
                try {
                    validateMarketSubmit(command, events)
                } catch (error: MatchingResultException) {
                    throw error
                } catch (_: IllegalArgumentException) {
                    throw MatchingResultException(MatchingResultException.Reason.INVALID_RESULT, "시장가 결과의 단위 또는 정책이 잘못됐습니다")
                }
                return
            }
            requireResult(command.price != null && command.quantity != null, "지정가 주문의 가격·수량이 잘못됐습니다")
            requireResult(command.quoteBudget == null, "지정가에 시장가 예산이 포함됐습니다")
            val limitPrice = requireNotNull(command.price)
            val initialQuantity = requireNotNull(command.quantity)
            val immediate = command.timeInForce != TimeInForce.GTC
            requireResult(!immediate || events.last() is LimitOrderTerminated, "지정가 즉시 주문 결과에 종료 이벤트가 없습니다")
            var totalQuantity = 0L
            events.forEachIndexed { index, event ->
                when (event) {
                    is TradeExecuted -> {
                        requireResult(
                            event.takerOrderId == command.orderId && event.takerUserId == command.userId && event.side == command.side,
                            "체결의 taker 정보가 원본 제출과 다릅니다",
                        )
                        requireResult(event.makerOrderId != command.orderId && event.quantity.value > 0, "체결 상대 또는 수량이 잘못됐습니다")
                        requireResult(
                            if (command.side == Side.BUY) event.price <= limitPrice else event.price >= limitPrice,
                            "체결가가 지정가 조건을 위반합니다",
                        )
                        totalQuantity = exactAdd(totalQuantity, event.quantity.value)
                    }

                    is OrderEnteredBook -> {
                        requireResult(!immediate && index == events.lastIndex, "잔량 대기는 GTC 결과의 마지막 이벤트여야 합니다")
                        requireResult(
                            event.orderId == command.orderId && event.userId == command.userId && event.side == command.side &&
                                event.price == command.price && event.remainingQuantity.value > 0,
                            "잔량 대기 정보가 원본 제출과 다릅니다",
                        )
                        totalQuantity = exactAdd(totalQuantity, event.remainingQuantity.value)
                    }

                    is LimitOrderTerminated -> {
                        requireResult(
                            immediate && event.timeInForce == command.timeInForce && index == events.lastIndex &&
                                event.orderId == command.orderId && event.filledQuantity.value == totalQuantity,
                            "지정가 즉시 주문 종료가 원본 제출·체결과 다릅니다",
                        )
                        requireResult(
                            event.timeInForce != TimeInForce.FOK || event.filledQuantity.isZero() || event.cancelledQuantity.isZero(),
                            "지정가 FOK는 일부만 체결할 수 없습니다",
                        )
                        totalQuantity = exactAdd(totalQuantity, event.cancelledQuantity.value)
                    }

                    else -> {
                        requireResult(false, "제출 결과에 취소 이벤트가 포함됐습니다")
                    }
                }
            }
            requireResult(totalQuantity == initialQuantity.value, "체결 수량과 잔량의 합이 원수량과 다릅니다")
        }

        private fun validateMarketSubmit(
            command: SubmitOrderCommand,
            events: List<MatchingEvent>,
        ) {
            validateMarketCommand(command)
            val market = requireNotNull(command.marketDefinition)
            val feeRate = requireNotNull(command.takerFeePartsPerMillion)
            val termination = events.last() as? MarketOrderTerminated
            requireResult(termination != null, "시장가 결과는 종료 이벤트로 끝나야 합니다")
            val ended = requireNotNull(termination)
            requireResult(
                ended.orderId == command.orderId && ended.userId == command.userId && ended.side == command.side,
                "시장가 종료 대상이 원본 제출과 다릅니다",
            )
            ended.referencePrice?.let { reference -> market.requireOrderUnits(reference, Quantity.ZERO) }
            var totalQuantity = 0L
            var totalQuote = 0L
            var previousPrice: Price? = null
            for (index in 0 until events.lastIndex) {
                val event = events[index]
                requireResult(event is TradeExecuted, "시장가 결과에 체결 이외의 중간 이벤트가 있습니다")
                val trade = event as TradeExecuted
                requireResult(
                    trade.takerOrderId == command.orderId && trade.takerUserId == command.userId && trade.side == command.side &&
                        trade.makerOrderId != command.orderId && trade.quantity.value > 0,
                    "시장가 체결의 주문 정보 또는 수량이 잘못됐습니다",
                )
                market.requireOrderUnits(trade.price, trade.quantity)
                val reference = ended.referencePrice
                requireResult(reference != null && marketPriceProtected(command, reference, trade.price), "시장가 체결이 가격 보호를 벗어났습니다")
                if (previousPrice == null) {
                    requireResult(trade.price == reference, "시장가 기준은 최초 체결의 최우선 호가여야 합니다")
                } else {
                    requireResult(
                        if (command.side == Side.BUY) trade.price >= previousPrice else trade.price <= previousPrice,
                        "시장가 체결 가격 우선순위가 잘못됐습니다",
                    )
                }
                previousPrice = trade.price
                totalQuantity = exactAdd(totalQuantity, trade.quantity.value)
                totalQuote = exactAdd(totalQuote, calculateQuoteAmount(trade.price, trade.quantity, market.baseAssetScale).value)
            }
            val actualFee = calculateMarketOrderFee(Amount(totalQuote), feeRate)
            requireResult(
                ended.executedQuantity.value == totalQuantity && ended.executedQuoteAmount.value == totalQuote &&
                    ended.actualFee == actualFee,
                "시장가 종료 합계가 체결 목록 또는 누적 수수료와 다릅니다",
            )
            when (command.side) {
                Side.BUY -> {
                    val budget = requireNotNull(command.quoteBudget)
                    val unused = ended.unusedQuoteBudget
                    requireResult(ended.remainingQuantity == null && unused != null, "예산형 매수에 수량 잔량이 있거나 반환 예산이 없습니다")
                    requireResult(
                        exactAdd(exactAdd(totalQuote, actualFee.value), requireNotNull(unused).value) == budget.value,
                        "시장가 매수 예산이 보존되지 않습니다",
                    )
                    requireResult(ended.reason != MarketOrderTerminationReason.QUANTITY_FILLED, "예산형 매수를 수량 전량 체결로 표시할 수 없습니다")
                }

                Side.SELL -> {
                    val remaining = ended.remainingQuantity
                    requireResult(ended.unusedQuoteBudget == null && remaining != null, "수량형 매도에 예산 잔량이 있거나 수량 잔량이 없습니다")
                    market.requireQuantityUnits(requireNotNull(remaining))
                    requireResult(
                        exactAdd(totalQuantity, remaining.value) == requireNotNull(command.quantity).value,
                        "시장가 매도 수량이 보존되지 않습니다",
                    )
                    requireResult(
                        (ended.reason == MarketOrderTerminationReason.QUANTITY_FILLED) == remaining.isZero() &&
                            ended.reason != MarketOrderTerminationReason.BUDGET_EXHAUSTED,
                        "수량형 매도의 종료 이유와 잔량이 다릅니다",
                    )
                }
            }
            requireResult(
                ended.referencePrice != null || (totalQuantity == 0L && ended.reason == MarketOrderTerminationReason.NO_LIQUIDITY),
                "기준 호가가 없는 시장가의 종료 상태가 잘못됐습니다",
            )
            requireResult(
                totalQuantity != 0L || ended.reason != MarketOrderTerminationReason.NO_LIQUIDITY || ended.referencePrice == null,
                "빈 주문장 종료에는 기준 호가가 없어야 합니다",
            )
            requireResult(
                ended.reason != MarketOrderTerminationReason.PRICE_PROTECTION || totalQuantity > 0,
                "가격 보호로 종료하려면 기준 호가의 체결이 있어야 합니다",
            )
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
                    requireResult(false, "취소 결과에 제출 이벤트가 포함됐습니다")
                }
            }
        }

        private fun requireResult(
            valid: Boolean,
            message: String,
        ) {
            if (!valid) throw MatchingResultException(MatchingResultException.Reason.INVALID_RESULT, message)
        }

        private fun exactAdd(
            left: Long,
            right: Long,
        ): Long =
            try {
                Math.addExact(left, right)
            } catch (_: ArithmeticException) {
                throw MatchingResultException(MatchingResultException.Reason.INVALID_RESULT, "수량 또는 순번의 정수 범위를 넘었습니다")
            }
    }
}

class MatchingResultException(
    val reason: Reason,
    message: String,
) : IllegalArgumentException(message) {
    enum class Reason {
        INVALID_RESULT,
        CONTENT_CONFLICT,
        DUPLICATE_SUBMIT,
    }
}
