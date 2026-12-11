package com.exchange.core.trading

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.matching.engine.BoundedSubmitPreparation
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicReferenceArray

/** 단일 서비스 스레드에서 입력 prefix·주문장·결과 전달 의무를 함께 변경하는 매칭 소유자다. */
class ReservedMatchingState(
    val configuration: MatchingIntakeConfiguration,
    directResultReads: Boolean = false,
) {
    private class Progress(
        ringCapacity: Int,
    ) {
        var appliedThrough = 0L
        var lastSourceAdmissionSequence = 0L
        var lastSourceMarketAdmissionSequence = 0L
        var resultIssued = 0L
        var fundsSettledThrough = 0L
        var settledDispatchThrough = 0L
        var settledEngineSequence = 0L
        var resultBytes = 0L
        var activeOrders = 0
        var activeBytes = 0L
        private val ring = if (ringCapacity > 0) AtomicReferenceArray<MatchingResultEnvelope>(ringCapacity) else null
        private val outstanding = if (ring == null) linkedMapOf<Long, MatchingResultEnvelope>() else null
        private var shiftedDispatchResults: MutableMap<Long, MatchingResultEnvelope>? = null
        private var expirations: TreeSet<FundsOrderDispatch>? = null
        val outstandingCount: Long get() = resultIssued - fundsSettledThrough

        fun resultForDispatch(sequence: Long): MatchingResultEnvelope? =
            shiftedDispatchResults?.get(sequence)
                ?: resultAt(sequence)?.takeIf { it.dispatchedInput?.dispatchSequence == sequence }

        fun nextExpiration(): FundsOrderDispatch? = expirations?.first()

        fun trackExpiration(input: FundsOrderDispatch) {
            if (input.order.expiresAtEpochMillis == null) return
            val deadlines = expirations ?: TreeSet(expirationOrder).also { expirations = it }
            check(deadlines.add(input))
        }

        fun forgetExpiration(input: FundsOrderDispatch) {
            if (input.order.expiresAtEpochMillis == null) return
            val deadlines = checkNotNull(expirations)
            check(deadlines.remove(input))
            if (deadlines.isEmpty()) expirations = null
        }

        fun resultAt(sequence: Long): MatchingResultEnvelope? {
            val slots = ring ?: return checkNotNull(outstanding)[sequence]
            if (sequence <= 0) return null
            val result = slots.get(slot(sequence, slots.length()))
            return result?.takeIf { it.resultSequence == sequence }
        }

        fun retain(result: MatchingResultEnvelope) {
            val dispatch = result.dispatchedInput?.dispatchSequence
            if (dispatch != null && dispatch != result.resultSequence) {
                val index = shiftedDispatchResults ?: HashMap<Long, MatchingResultEnvelope>().also { shiftedDispatchResults = it }
                check(index.put(dispatch, result) == null)
            }
            val slots = ring
            if (slots == null) {
                check(checkNotNull(outstanding).put(result.resultSequence, result) == null)
            } else {
                val index = slot(result.resultSequence, slots.length())
                check(slots.get(index) == null)
                slots.lazySet(index, result)
            }
        }

        fun retire(result: MatchingResultEnvelope) {
            val dispatch = result.dispatchedInput?.dispatchSequence
            if (dispatch != null && dispatch != result.resultSequence) {
                val index = checkNotNull(shiftedDispatchResults)
                check(index.remove(dispatch) === result)
                if (index.isEmpty()) shiftedDispatchResults = null
            }
            val slots = ring
            if (slots == null) {
                check(checkNotNull(outstanding).remove(result.resultSequence) === result)
            } else {
                val index = slot(result.resultSequence, slots.length())
                check(slots.get(index) === result)
                slots.lazySet(index, null)
            }
        }

        fun outstandingThrough(through: Long): List<MatchingResultEnvelope> {
            outstanding?.let { return it.values.takeWhile { result -> result.resultSequence <= through } }
            val count = Math.toIntExact(through - fundsSettledThrough)
            return List(count) { offset -> checkNotNull(resultAt(fundsSettledThrough + offset + 1)) }
        }

        private fun slot(
            sequence: Long,
            capacity: Int,
        ): Int = ((sequence - 1) % capacity).toInt()

        companion object {
            val expirationOrder =
                compareBy<FundsOrderDispatch> { checkNotNull(it.order.expiresAtEpochMillis) }.thenBy { it.dispatchSequence }
        }
    }

    private class Data(
        configuration: MatchingIntakeConfiguration,
        ringCapacity: Int,
    ) {
        val engine = MatchingEngine()
        val markets = configuration.markets.associate { it.market.marketId to Progress(ringCapacity) }
        val active = linkedMapOf<Pair<MarketId, OrderId>, FundsOrderDispatch>()
        val queryResults =
            configuration.queryRetention?.let {
                QueryFactRetention(
                    it,
                    true,
                    { fact: MatchingResultEnvelope -> fact.stream.marketId },
                    { fact -> fact.resultSequence },
                    configuration::queryResultCharge,
                )
            }
        var resultEntries = 0
        var resultBytes = 0L
        var activeBytes = 0L
        var lastMatchingTimeEpochMillis = 0L

        fun observeTime(timestamp: Long): Long {
            lastMatchingTimeEpochMillis = maxOf(lastMatchingTimeEpochMillis, timestamp)
            return lastMatchingTimeEpochMillis
        }
    }

    private class PublishedResults(
        val progress: Progress,
        val settled: Long,
        val issued: Long,
    )

    private val directMarket =
        if (directResultReads) {
            configuration.markets
                .singleOrNull()
                ?.market
                ?.marketId
        } else {
            null
        }
    private val ringCapacity =
        directMarket?.let { market ->
            val limits = configuration.limits
            val local = limits.marketLimits.getValue(market)
            minOf(
                limits.maxResultEntries.toLong(),
                local.maxResultEntries.toLong(),
                limits.maxResultBytes / MatchingResultCharge.RESULT_FIXED_BYTES,
                local.maxResultBytes / MatchingResultCharge.RESULT_FIXED_BYTES,
            ).toInt()
        } ?: 0
    private val directStream = if (ringCapacity > 0) configuration.resultStream(checkNotNull(directMarket)) else null

    @Volatile
    private var publishedResults: PublishedResults? = null

    private var data: Data? = null
    var isBlocked: Boolean = false
        private set
    val lifecycle: TradingLifecycle get() =
        if (isBlocked) {
            TradingLifecycle.QUARANTINED
        } else if (data ==
            null
        ) {
            TradingLifecycle.UNINITIALIZED
        } else {
            TradingLifecycle.RUNNING
        }

    fun initialize(): InitializationReceipt {
        check(!isBlocked) { "matching owner is blocked" }
        if (data != null) return InitializationReceipt.ALREADY_INITIALIZED
        data = Data(configuration, ringCapacity)
        return InitializationReceipt.INITIALIZED
    }

    fun apply(
        input: FundsOrderDispatch,
        timestamp: Long = 0L,
    ): MatchingIntakeReply {
        val state = usable()
        if (input.formatVersion != configuration.inputContractVersion || input.dispatchSequence <= 0 ||
            !configuration.matches(input.stream)
        ) {
            return MatchingIntakeReply(MatchingIntakeStatus.INVALID_STREAM)
        }
        val progress = state.markets.getValue(input.stream.marketId)

        fun ack() = FundsMatchingAppliedAck(input.stream, progress.appliedThrough, configuration.context(input.stream.marketId))
        if (input.dispatchSequence <= progress.appliedThrough) {
            val old = progress.resultForDispatch(input.dispatchSequence)
            if (old != null && old.input != input) return MatchingIntakeReply(MatchingIntakeStatus.CONTENT_CONFLICT)
            observeTime(state, timestamp)
            if (old == null) return MatchingIntakeReply(MatchingIntakeStatus.PRUNED, ack = ack())
            return MatchingIntakeReply(MatchingIntakeStatus.DUPLICATE, old, ack())
        }
        val next = next(progress.appliedThrough)
        if (next == null) return MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
        if (input.dispatchSequence != next) return MatchingIntakeReply(MatchingIntakeStatus.GAP, expectedSequence = next)
        try {
            MatchingInputValidation.requireValid(configuration, input)
            if (input.isCancellation) {
                require(input.admissionSequence <= progress.lastSourceAdmissionSequence) { "cancellation precedes its admission" }
                require(input.marketAdmissionSequence <= progress.lastSourceMarketAdmissionSequence)
                val target = requireNotNull(input.cancel).targetInputSequence
                val known = state.active[input.stream.marketId to input.order.orderId] ?: progress.resultForDispatch(target)?.input
                known?.let { MatchingInputValidation.requireCancellationOrigin(input, it) }
            } else {
                require(input.admissionSequence > progress.lastSourceAdmissionSequence) { "source admission does not advance" }
                require(input.marketAdmissionSequence == Math.addExact(progress.lastSourceMarketAdmissionSequence, 1)) {
                    "source market admission does not advance"
                }
            }
        } catch (_: IllegalArgumentException) {
            return MatchingIntakeReply(MatchingIntakeStatus.INVALID_INPUT)
        } catch (_: ArithmeticException) {
            return MatchingIntakeReply(MatchingIntakeStatus.INVALID_INPUT)
        }
        val matchingTime = observeTime(state, timestamp)
        val expirations = expireDue(state, progress, matchingTime)
        val nextDeadline = progress.nextExpiration()?.order?.expiresAtEpochMillis
        val before = state.engine.lastEngineSequence(input.stream.marketId)
        val resultSequence = next(progress.resultIssued)
        val reply =
            when {
                before == Long.MAX_VALUE || resultSequence == null -> MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
                nextDeadline != null && nextDeadline <= matchingTime -> MatchingIntakeReply(MatchingIntakeStatus.BUSY)
                else -> applyNext(state, progress, input, matchingTime, before, resultSequence)
            }
        return if (expirations.isEmpty()) reply else reply.copy(expirations = expirations)
    }

    private fun applyNext(
        state: Data,
        progress: Progress,
        input: FundsOrderDispatch,
        matchingTime: Long,
        before: Long,
        resultSequence: Long,
    ): MatchingIntakeReply {
        if (input.isCancellation) return applyCancellation(state, progress, input, before, resultSequence)
        val deadline = input.order.expiresAtEpochMillis
        val expiredAt = matchingTime.takeIf { deadline != null && deadline <= it }
        // 어떤 제출 이벤트도 고정폭만으로 32 byte 이상이다. 이 보수적 하한을 넘는 계획은
        // 전체 결과에도 들어갈 수 없으므로 작은 byte 예산에서 거대한 임시 목록을 만들지 않는다.
        val candidateEvents = minOf(configuration.limits.maxResultEvents.toLong(), configuration.limits.maxSingleResultBytes / 32).toInt()
        val prepared =
            if (expiredAt == null) {
                state.engine.prepareSubmitBounded(MatchingInputValidation.command(input), candidateEvents)
            } else {
                null
            }
        if (prepared is BoundedSubmitPreparation.SequenceExhausted) return MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
        var plan = (prepared as? BoundedSubmitPreparation.Prepared)?.plan
        var result =
            when {
                expiredAt != null -> rejected(input, before, resultSequence, MatchingNotExecutedReason.EXPIRED, expiredAt)
                plan == null -> rejected(input, before, resultSequence, MatchingNotExecutedReason.RESULT_TOO_LARGE)
                else -> matched(state, input, plan, before, resultSequence)
            }
        if (configuration.exceedsResultBudget(result)) {
            check(expiredAt == null) { "matching result budget cannot retain an expired admission" }
            result = rejected(input, before, resultSequence, MatchingNotExecutedReason.RESULT_TOO_LARGE)
            plan = null
        }
        var removed =
            if (plan ==
                null
            ) {
                emptyList()
            } else {
                result.effects.drop(1).filter { it.disposition == MatchingOrderDisposition.TERMINAL }
            }
        var add = result.outcome == MatchingOutcome.MATCHED && result.effects.first().disposition == MatchingOrderDisposition.RESTING

        fun activeBytesAfter(): Long {
            var bytes = state.activeBytes
            for (effect in removed) bytes = Math.subtractExact(bytes, MatchingResultCharge.active(effect.origin))
            return if (add) Math.addExact(bytes, MatchingResultCharge.active(input)) else bytes
        }

        fun localBytesAfter(): Long {
            var bytes = progress.activeBytes
            for (effect in removed) bytes = Math.subtractExact(bytes, MatchingResultCharge.active(effect.origin))
            return if (add) Math.addExact(bytes, MatchingResultCharge.active(input)) else bytes
        }
        val local = configuration.limits.marketLimits.getValue(input.stream.marketId)
        if (state.active.size.toLong() - removed.size + (if (add) 1 else 0) > configuration.limits.maxActiveOrders ||
            progress.activeOrders.toLong() - removed.size + (if (add) 1 else 0) > local.maxActiveOrders ||
            activeBytesAfter() > configuration.limits.maxActiveBytes || localBytesAfter() > local.maxActiveBytes
        ) {
            result = rejected(input, before, resultSequence, MatchingNotExecutedReason.ACTIVE_ORDER_LIMIT)
            plan = null
            removed = emptyList()
            add = false
        }
        val bytes = result.canonicalBytes
        if (!canRetain(state, progress, result)) return MatchingIntakeReply(MatchingIntakeStatus.BUSY)
        MatchingInputValidation.requireResult(configuration, result)
        val newActiveBytes = activeBytesAfter()
        val newLocalBytes = localBytesAfter()
        val newResultBytes = Math.addExact(state.resultBytes, bytes)
        val newLocalResultBytes = Math.addExact(progress.resultBytes, bytes)
        val newResultCount = Math.addExact(state.resultEntries, 1)
        val newLocalActiveCount = progress.activeOrders - removed.size + if (add) 1 else 0
        // 여기부터는 일부 쓰기가 끝났을 수 있다. 예상 밖 오류는 롤백 성공으로 꾸미지 않고 소유자를 차단한다.
        mutate {
            if (plan != null) state.engine.apply(plan)
            for (effect in removed) {
                check(state.active.remove(input.stream.marketId to effect.orderId) == effect.origin)
                progress.forgetExpiration(effect.origin)
            }
            if (add) {
                check(state.active.put(input.stream.marketId to input.order.orderId, input) == null)
                progress.trackExpiration(input)
            }
            progress.retain(result)
            state.queryResults?.record(result)
            progress.appliedThrough = input.dispatchSequence
            progress.lastSourceAdmissionSequence = input.admissionSequence
            progress.lastSourceMarketAdmissionSequence = input.marketAdmissionSequence
            progress.resultIssued = result.resultSequence
            progress.resultBytes = newLocalResultBytes
            progress.activeOrders = newLocalActiveCount
            progress.activeBytes = newLocalBytes
            state.activeBytes = newActiveBytes
            state.resultBytes = newResultBytes
            state.resultEntries = newResultCount
            for (effect in result.effects) {
                if (effect.disposition == MatchingOrderDisposition.TERMINAL ||
                    effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.IOC_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.FOK_TERMINATED
                ) {
                    state.engine.releaseTerminalOrderIdentity(input.stream.marketId, effect.orderId)
                }
            }
        }
        val ack = FundsMatchingAppliedAck(input.stream, progress.appliedThrough, configuration.context(input.stream.marketId))
        return MatchingIntakeReply(MatchingIntakeStatus.APPLIED, result, ack)
    }

    /** 이미 관측한 마감은 구 리더보다 시계가 느린 새 리더에서도 즉시 처리할 수 있다. */
    fun nextExpirationEpochMillis(): Long? {
        val state = usable()
        var earliest: Long? = null
        for (progress in state.markets.values) {
            val deadline = progress.nextExpiration()?.order?.expiresAtEpochMillis ?: continue
            if (deadline <= state.lastMatchingTimeEpochMillis) return 0L
            if (earliest == null || deadline < earliest) earliest = deadline
        }
        return earliest
    }

    fun expireDue(
        marketId: MarketId,
        timestamp: Long,
    ): List<MatchingResultEnvelope> {
        val state = usable()
        val progress = state.markets.getValue(marketId)
        return expireDue(state, progress, observeTime(state, timestamp))
    }

    private fun observeTime(
        state: Data,
        timestamp: Long,
    ): Long = if (configuration.inputContractVersion == 2) state.observeTime(timestamp) else 0L

    private fun expireDue(
        state: Data,
        progress: Progress,
        matchingTime: Long,
    ): List<MatchingResultEnvelope> {
        var origin = progress.nextExpiration() ?: return emptyList()
        if (checkNotNull(origin.order.expiresAtEpochMillis) > matchingTime) return emptyList()
        val expirations = ArrayList<MatchingResultEnvelope>()
        while (checkNotNull(origin.order.expiresAtEpochMillis) <= matchingTime) {
            val before = state.engine.lastEngineSequence(origin.stream.marketId)
            val resultSequence = next(progress.resultIssued) ?: break
            if (before == Long.MAX_VALUE) break
            val reply = applyCancellation(state, progress, origin, before, resultSequence, expiredAt = matchingTime)
            if (reply.status == MatchingIntakeStatus.BUSY) break
            expirations += checkNotNull(reply.result)
            origin = progress.nextExpiration() ?: break
        }
        return expirations
    }

    private fun canRetain(
        state: Data,
        progress: Progress,
        result: MatchingResultEnvelope,
    ): Boolean {
        val local = configuration.limits.marketLimits.getValue(result.stream.marketId)
        if (state.resultEntries >= configuration.limits.maxResultEntries || progress.outstandingCount >= local.maxResultEntries) {
            return false
        }
        val bytes = result.canonicalBytes
        if (bytes > configuration.limits.maxResultBytes - state.resultBytes || bytes > local.maxResultBytes - progress.resultBytes) {
            return false
        }
        return state.queryResults?.canRecord(result.stream.marketId, configuration.queryResultCharge(result)) != false
    }

    /** 전체 결과의 단일건·누적 예산을 확인한 뒤에만 취소 후보와 prefix를 함께 반영한다. */
    private fun applyCancellation(
        state: Data,
        progress: Progress,
        input: FundsOrderDispatch,
        before: Long,
        resultSequence: Long,
        expiredAt: Long? = null,
    ): MatchingIntakeReply {
        val command =
            if (expiredAt == null) MatchingInputValidation.cancelCommand(input) else MatchingInputValidation.expirationCommand(input)
        val plan = state.engine.prepareCancel(command)
        val origin = state.active[input.stream.marketId to input.order.orderId]
        val event = plan.event
        check(event !is OrderCancelRejected || (expiredAt == null && event.reason == "order not found")) {
            "matching cancellation owner differs"
        }
        val disposition = if (expiredAt == null) MatchingOrderDisposition.CANCELLED else MatchingOrderDisposition.EXPIRED
        val effects =
            if (event is OrderCancelled) {
                listOf(
                    MatchingOrderEffect(checkNotNull(origin), event.remainingQuantity, Quantity.ZERO, disposition),
                )
            } else {
                check(origin == null) { "matching cancellation origin remains without an order" }
                emptyList()
            }
        val outcome =
            when {
                expiredAt != null -> MatchingOutcome.EXPIRED
                event is OrderCancelled -> MatchingOutcome.CANCELLED
                else -> MatchingOutcome.CANCEL_REJECTED
            }
        val result =
            MatchingResultEnvelope(
                configuration.resultStream(input.stream.marketId),
                resultSequence,
                input,
                outcome,
                null,
                before,
                plan.lastEngineSequence,
                plan.events,
                effects,
                expiredAtEpochMillis = expiredAt,
            )
        MatchingInputValidation.requireResult(configuration, result)
        val bytes = result.canonicalBytes
        if (!canRetain(state, progress, result)) return MatchingIntakeReply(MatchingIntakeStatus.BUSY)
        val releasedBytes = if (effects.isEmpty()) 0L else MatchingResultCharge.active(checkNotNull(origin))
        val activeBytes = Math.subtractExact(state.activeBytes, releasedBytes)
        val localActiveBytes = Math.subtractExact(progress.activeBytes, releasedBytes)
        val resultBytes = Math.addExact(state.resultBytes, bytes)
        val localResultBytes = Math.addExact(progress.resultBytes, bytes)
        val resultEntries = Math.addExact(state.resultEntries, 1)
        mutate {
            state.engine.apply(plan)
            if (effects.isNotEmpty()) {
                check(state.active.remove(input.stream.marketId to input.order.orderId) == origin)
                progress.forgetExpiration(checkNotNull(origin))
                progress.activeOrders--
                state.engine.releaseTerminalOrderIdentity(input.stream.marketId, input.order.orderId)
            }
            progress.retain(result)
            state.queryResults?.record(result)
            if (expiredAt == null) progress.appliedThrough = input.dispatchSequence
            progress.resultIssued = result.resultSequence
            progress.resultBytes = localResultBytes
            progress.activeBytes = localActiveBytes
            state.activeBytes = activeBytes
            state.resultBytes = resultBytes
            state.resultEntries = resultEntries
        }
        val ack =
            if (expiredAt == null) {
                FundsMatchingAppliedAck(input.stream, progress.appliedThrough, configuration.context(input.stream.marketId))
            } else {
                null
            }
        return MatchingIntakeReply(MatchingIntakeStatus.APPLIED, result, ack)
    }

    val queryRetentionConfiguration: QueryRetentionConfiguration? get() = configuration.queryRetention

    fun readQueryResults(
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): QueryFactsRead<MatchingResultEnvelope> {
        val state = usable()
        if (!configuration.matches(stream)) return QueryFactsRead(QueryFactsReadStatus.INVALID_STREAM)
        return state.queryResults?.read(stream.marketId, fromSequence, maxEntries, maxBytes)
            ?: QueryFactsRead(QueryFactsReadStatus.DISABLED)
    }

    fun queryResultsProgress(stream: MatchingResultStream): QueryFactsProgress? {
        val state = usable()
        if (!configuration.matches(stream)) return null
        return state.queryResults?.progress(stream.marketId)
    }

    fun acknowledgeQueryResults(
        consumerId: String,
        stream: MatchingResultStream,
        through: Long,
    ): QueryFactsAck {
        val state = usable()
        if (!configuration.matches(stream)) return QueryFactsAck(QueryFactsAckStatus.INVALID_STREAM, 0)
        val retained = state.queryResults ?: return QueryFactsAck(QueryFactsAckStatus.DISABLED, 0)
        var reply: QueryFactsAck? = null
        mutate { reply = retained.acknowledge(consumerId, stream.marketId, through) }
        return checkNotNull(reply)
    }

    fun readResults(
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): MatchingResultRead {
        val state = usable()
        if (!configuration.matches(stream)) return MatchingResultRead(MatchingResultReadStatus.INVALID_STREAM)
        if (fromSequence <= 0 || maxEntries <= 0 || maxBytes <= 0) return MatchingResultRead(MatchingResultReadStatus.INVALID_QUERY)
        val progress = state.markets.getValue(stream.marketId)
        return checkNotNull(
            readResultPage(progress, fromSequence, maxEntries, maxBytes, progress.fundsSettledThrough, progress.resultIssued),
        )
    }

    /** 매칭 소유 스레드가 단일 적용이나 배치 적용을 끝낸 뒤에만 호출한다. */
    fun publishCommittedResults() {
        val stream = directStream ?: return
        val progress = usable().markets.getValue(stream.marketId)
        val previous = publishedResults
        if (previous != null && previous.progress === progress && previous.settled == progress.fundsSettledThrough &&
            previous.issued == progress.resultIssued
        ) {
            return
        }
        publishedResults = PublishedResults(progress, progress.fundsSettledThrough, progress.resultIssued)
    }

    fun invalidateCommittedResults() {
        publishedResults = null
    }

    fun hasCommittedResultAt(
        stream: MatchingResultStream,
        sequence: Long,
    ): Boolean {
        if (stream != directStream) return false
        val published = publishedResults ?: return false
        return sequence > published.settled && sequence <= published.issued
    }

    /** 공개 순번이나 슬롯 변경과 읽기가 겹치면 한 번 더 읽고, 계속 겹치면 소유 스레드 조회로 넘긴다. */
    fun readCommittedResults(
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): MatchingResultRead? {
        if (stream != directStream || fromSequence <= 0 || maxEntries <= 0 || maxBytes <= 0) return null
        repeat(2) {
            val published = publishedResults ?: return null
            if (fromSequence > published.issued && fromSequence != next(published.issued)) return null
            val page = readResultPage(published.progress, fromSequence, maxEntries, maxBytes, published.settled, published.issued)
            if (page != null && publishedResults === published) return page
        }
        return null
    }

    private fun readResultPage(
        progress: Progress,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
        settled: Long,
        issued: Long,
    ): MatchingResultRead? {
        fun reply(
            status: MatchingResultReadStatus,
            rows: List<MatchingResultEnvelope> = emptyList(),
            required: Long = 0,
        ): MatchingResultRead {
            val cursor =
                when {
                    rows.isNotEmpty() -> next(rows.last().resultSequence)
                    status == MatchingResultReadStatus.PRUNED -> next(settled)
                    status == MatchingResultReadStatus.BATCH || status == MatchingResultReadStatus.BATCH_TOO_SMALL -> fromSequence
                    else -> null
                }
            return MatchingResultRead(status, rows, settled, issued, required, cursor)
        }
        if (fromSequence <= settled) return reply(MatchingResultReadStatus.PRUNED)
        if (fromSequence > issued) {
            return reply(
                if (fromSequence == next(issued)) {
                    MatchingResultReadStatus.BATCH
                } else {
                    MatchingResultReadStatus.INVALID_QUERY
                },
            )
        }
        val rows = ArrayList<MatchingResultEnvelope>()
        var bytes = 0L
        var sequence: Long? = fromSequence
        while (sequence != null && sequence <= issued && rows.size < maxEntries) {
            val result = progress.resultAt(sequence) ?: return null
            val charge = result.canonicalBytes
            if (charge >
                maxBytes - bytes
            ) {
                return if (rows.isEmpty()) {
                    reply(
                        MatchingResultReadStatus.BATCH_TOO_SMALL,
                        required = charge,
                    )
                } else {
                    reply(MatchingResultReadStatus.BATCH, rows)
                }
            }
            rows.add(result)
            bytes = Math.addExact(bytes, charge)
            sequence = next(sequence)
        }
        return reply(MatchingResultReadStatus.BATCH, rows)
    }

    fun acknowledgeFundsSettled(ack: MatchingFundsSettledAck): MatchingResultAck {
        val state = usable()
        if (!configuration.matches(ack.stream)) return MatchingResultAck(MatchingResultAckStatus.INVALID_STREAM, 0)
        val progress = state.markets.getValue(ack.stream.marketId)

        fun reply(status: MatchingResultAckStatus) = MatchingResultAck(status, progress.fundsSettledThrough)
        if (ack.context != configuration.context(ack.stream.marketId)) return reply(MatchingResultAckStatus.INVALID_POLICY)
        if (ack.through < 0) return reply(MatchingResultAckStatus.INVALID_SEQUENCE)
        if (ack.through > progress.resultIssued) return reply(MatchingResultAckStatus.FUTURE_ACK)
        if (ack.through <= progress.fundsSettledThrough) return reply(MatchingResultAckStatus.ACKNOWLEDGED)
        val retired = progress.outstandingThrough(ack.through)
        check(
            retired.isNotEmpty() && retired.first().resultSequence == Math.addExact(progress.fundsSettledThrough, 1) &&
                retired.last().resultSequence == ack.through,
        )
        var expected = progress.fundsSettledThrough
        var settledDispatch = progress.settledDispatchThrough
        var bytes = 0L
        for (result in retired) {
            check(result.resultSequence == Math.addExact(expected, 1))
            expected = result.resultSequence
            result.dispatchedInput?.let { input ->
                check(input.dispatchSequence == Math.addExact(settledDispatch, 1))
                settledDispatch = input.dispatchSequence
            }
            bytes = Math.addExact(bytes, result.canonicalBytes)
        }
        val remainingBytes = Math.subtractExact(progress.resultBytes, bytes)
        val totalBytes = Math.subtractExact(state.resultBytes, bytes)
        val count = Math.subtractExact(state.resultEntries, retired.size)
        mutate {
            for (result in retired) progress.retire(result)
            progress.fundsSettledThrough = ack.through
            progress.settledDispatchThrough = settledDispatch
            progress.settledEngineSequence = retired.last().engineSequenceAfter
            progress.resultBytes = remainingBytes
            state.resultBytes = totalBytes
            state.resultEntries = count
        }
        return reply(MatchingResultAckStatus.ACKNOWLEDGED)
    }

    fun restingOrders(marketId: MarketId): List<RestingOrderSnapshot> {
        configuration.stream(marketId)
        return usable().engine.restingOrders(marketId)
    }

    fun lastEngineSequence(marketId: MarketId): Long {
        configuration.stream(marketId)
        return usable().engine.lastEngineSequence(marketId)
    }

    data class RecoveryOrders(
        val appliedThrough: Long,
        val resultIssued: Long,
        val orders: List<RestingOrderSnapshot>,
        val nextOffset: Int?,
    )

    /** 복구 대사는 현재 주문장과 순번만 읽는다. 재전송용 매칭 자료는 복사하지 않는다. */
    fun recoveryOrders(
        marketId: MarketId,
        offset: Int,
        maxRows: Int,
    ): RecoveryOrders? {
        require(offset >= 0 && maxRows > 0)
        val state = usable()
        val progress = state.markets.getValue(marketId)
        if (offset > progress.activeOrders) return null
        val orders = state.engine.restingOrders(marketId, offset, maxRows)
        val endOffset = offset + orders.size
        return RecoveryOrders(progress.appliedThrough, progress.resultIssued, orders, endOffset.takeIf { it < progress.activeOrders })
    }

    fun recoveryState(): MatchingRoleRecoveryState {
        val state = usable()
        return MatchingRoleRecoveryState(
            configuration,
            TradingLifecycle.RUNNING,
            state.engine.activeCheckpoint(),
            state.active.values.toList(),
            configuration.markets.map { context ->
                val progress = state.markets.getValue(context.market.marketId)
                MatchingStreamRecovery(
                    configuration.stream(context.market.marketId),
                    progress.appliedThrough,
                    progress.lastSourceAdmissionSequence,
                    progress.resultIssued,
                    progress.fundsSettledThrough,
                    progress.settledEngineSequence,
                    progress.outstandingThrough(progress.resultIssued),
                    progress.resultBytes,
                    progress.activeOrders,
                    progress.activeBytes,
                    progress.lastSourceMarketAdmissionSequence,
                    progress.settledDispatchThrough,
                )
            },
            state.resultEntries,
            state.resultBytes,
            state.active.size,
            state.activeBytes,
            state.queryResults?.let { retained ->
                configuration.markets.associate { it.market.marketId to retained.snapshot(it.market.marketId) }
            } ?: emptyMap(),
            state.lastMatchingTimeEpochMillis,
        )
    }

    /** 복원 실패 자료를 실행 상태로 공개하지 않는다. 임시 엔진이 모든 관계 검사를 통과한 뒤 게시한다. */
    fun restore(saved: MatchingRoleRecoveryState) {
        check(!isBlocked && data == null) { "matching restore requires an empty owner" }
        try {
            require(saved.configuration == configuration && saved.lifecycle == TradingLifecycle.RUNNING) {
                "matching recovery configuration or lifecycle differs"
            }
            require(saved.lastMatchingTimeEpochMillis >= 0L)
            require(configuration.inputContractVersion == 2 || saved.lastMatchingTimeEpochMillis == 0L)
            val restored = Data(configuration, ringCapacity)
            restored.observeTime(saved.lastMatchingTimeEpochMillis)
            validateRecovery(saved, restored)
            restoreQueryResults(saved, restored)
            data = restored
        } catch (failure: Throwable) {
            isBlocked = true
            throw failure
        }
    }

    private fun restoreQueryResults(
        saved: MatchingRoleRecoveryState,
        restored: Data,
    ) {
        val retained = restored.queryResults
        if (retained == null) {
            require(saved.queryResults.isEmpty()) { "matching query recovery capability differs" }
            return
        }
        require(saved.queryResults.keys == configuration.markets.map { it.market.marketId }.toSet()) {
            "matching query recovery stream coverage differs"
        }
        for (row in saved.streams) {
            val query = saved.queryResults.getValue(row.stream.marketId)
            require(query.issued == row.resultIssued) { "matching query result frontier differs" }
            var engine: Long? = null
            var sourceAdmission = 0L
            var marketAdmission =
                Math.subtractExact(
                    row.lastSourceMarketAdmissionSequence,
                    query.entries.count { it.dispatchedInput?.isCancellation == false }.toLong(),
                )
            val retiredDispatch = Math.subtractExact(row.appliedThrough, query.entries.count { it.dispatchedInput != null }.toLong())
            require(retiredDispatch in 0..query.retiredThrough && marketAdmission in 0..retiredDispatch) {
                "query result source market frontier differs"
            }
            var appliedDispatch = retiredDispatch
            if (query.retiredThrough == 0L) {
                require(query.entries.isEmpty() || query.entries.first().engineSequenceBefore == 0L) {
                    "initial query result frontier contains past matching events"
                }
            }
            retained.restore(row.stream.marketId, query) { result ->
                MatchingInputValidation.requireResult(configuration, result)
                require(!configuration.exceedsResultBudget(result)) { "query result exceeds the permanent budget" }
                require(result.stream == configuration.resultStream(row.stream.marketId))
                engine?.let { require(result.engineSequenceBefore == it) { "query result engine prefix differs" } }
                engine = result.engineSequenceAfter
                row.outstanding.firstOrNull { it.resultSequence == result.resultSequence }?.let { require(it == result) }
                require(result.input.admissionSequence <= row.lastSourceAdmissionSequence)
                result.expiredAtEpochMillis?.let { require(it <= restored.lastMatchingTimeEpochMillis) }
                val dispatchedInput = result.dispatchedInput
                if (dispatchedInput == null) {
                    require(result.input.dispatchSequence <= appliedDispatch)
                } else {
                    appliedDispatch = Math.addExact(appliedDispatch, 1L)
                    require(dispatchedInput.dispatchSequence == appliedDispatch)
                }
                if (dispatchedInput?.isCancellation != false) {
                    require(result.input.marketAdmissionSequence <= marketAdmission)
                    if (sourceAdmission > 0L) require(result.input.admissionSequence <= sourceAdmission)
                } else {
                    require(result.input.admissionSequence > sourceAdmission) { "query result source admission does not advance" }
                    require(result.input.marketAdmissionSequence == Math.addExact(marketAdmission, 1L)) {
                        "query result source market admission does not advance"
                    }
                    sourceAdmission = result.input.admissionSequence
                    marketAdmission = result.input.marketAdmissionSequence
                }
            }
            require(sourceAdmission == 0L || sourceAdmission == row.lastSourceAdmissionSequence)
            require(marketAdmission == row.lastSourceMarketAdmissionSequence && appliedDispatch == row.appliedThrough)
            engine?.let { require(it == restored.engine.lastEngineSequence(row.stream.marketId)) }
            if (query.entries.isNotEmpty()) {
                validateSuffix(
                    MatchingStreamRecovery(
                        row.stream,
                        row.appliedThrough,
                        row.lastSourceAdmissionSequence,
                        row.resultIssued,
                        query.retiredThrough,
                        query.entries.first().engineSequenceBefore,
                        query.entries,
                        query.retainedBytes,
                        row.activeOrders,
                        row.activeBytes,
                        row.lastSourceMarketAdmissionSequence,
                        retiredDispatch,
                    ),
                    restored.engine.restingOrders(row.stream.marketId),
                    restored.active,
                )
            }
        }
    }

    private fun validateRecovery(
        saved: MatchingRoleRecoveryState,
        restored: Data,
    ) {
        require(
            saved.streams.map {
                it.stream
            } ==
                configuration.markets.map {
                    configuration.stream(
                        it.market.marketId,
                    )
                },
        ) { "matching recovery stream coverage or order differs" }
        require(saved.active.size <= configuration.limits.maxActiveOrders)
        require(
            saved.matching.markets.all { it.marketId in restored.markets } &&
                saved.matching.markets
                    .map { it.marketId }
                    .distinct()
                    .size == saved.matching.markets.size,
        )
        require(
            saved.matching.markets.map {
                it.marketId.value
            } ==
                saved.matching.markets
                    .map { it.marketId.value }
                    .sorted(),
        ) { "matching checkpoint market order differs" }
        restored.engine.restoreActiveCheckpoint(saved.matching)
        for (row in saved.streams) {
            val progress = restored.markets.getValue(row.stream.marketId)
            val local = configuration.limits.marketLimits.getValue(row.stream.marketId)
            require(row.appliedThrough in 0..row.resultIssued && row.fundsSettledThrough in 0..row.resultIssued)
            require(row.settledDispatchThrough in 0..minOf(row.appliedThrough, row.fundsSettledThrough))
            val expirations = row.resultIssued - row.appliedThrough
            require(expirations <= row.lastSourceMarketAdmissionSequence)
            require(expirations == 0L || restored.lastMatchingTimeEpochMillis > 0L)
            require(row.fundsSettledThrough - row.settledDispatchThrough <= row.settledEngineSequence)
            require(
                row.lastSourceMarketAdmissionSequence in 0..row.appliedThrough &&
                    row.lastSourceAdmissionSequence >= row.lastSourceMarketAdmissionSequence &&
                    (row.appliedThrough == 0L) == (row.lastSourceMarketAdmissionSequence == 0L) &&
                    (row.appliedThrough == 0L) == (row.lastSourceAdmissionSequence == 0L),
            )
            if (configuration.inputContractVersion == 1) {
                require(row.lastSourceMarketAdmissionSequence == row.appliedThrough && row.resultIssued == row.appliedThrough)
                require(row.settledDispatchThrough == row.fundsSettledThrough)
            }
            require(row.settledEngineSequence >= 0 && row.settledEngineSequence <= restored.engine.lastEngineSequence(row.stream.marketId))
            require(row.fundsSettledThrough != 0L || row.settledEngineSequence == 0L) {
                "initial settlement frontier cannot contain past matching events"
            }
            require(
                row.outstanding.size <= local.maxResultEntries &&
                    (ringCapacity == 0 || row.outstanding.size <= ringCapacity) &&
                    row.outstanding.size.toLong() == row.resultIssued - row.fundsSettledThrough,
            )
            var previous = row.fundsSettledThrough
            var appliedDispatch = row.settledDispatchThrough
            var engine = row.settledEngineSequence
            var source = 0L
            var marketSource =
                Math.subtractExact(
                    row.lastSourceMarketAdmissionSequence,
                    row.outstanding.count { it.dispatchedInput?.isCancellation == false }.toLong(),
                )
            require(marketSource in 0..row.settledDispatchThrough) { "matching recovery source market frontier differs" }
            var bytes = 0L
            for (result in row.outstanding) {
                MatchingInputValidation.requireResult(configuration, result)
                require(!configuration.exceedsResultBudget(result)) { "outstanding result exceeds the permanent budget" }
                require(result.input.stream == row.stream && result.resultSequence == Math.addExact(previous, 1))
                require(result.engineSequenceBefore == engine && result.input.admissionSequence <= row.lastSourceAdmissionSequence)
                result.expiredAtEpochMillis?.let { require(it <= restored.lastMatchingTimeEpochMillis) }
                val dispatchedInput = result.dispatchedInput
                if (dispatchedInput == null) {
                    require(result.input.dispatchSequence <= appliedDispatch)
                } else {
                    appliedDispatch = Math.addExact(appliedDispatch, 1L)
                    require(dispatchedInput.dispatchSequence == appliedDispatch)
                }
                if (dispatchedInput?.isCancellation == false) {
                    require(result.input.admissionSequence > source)
                    require(result.input.marketAdmissionSequence == Math.addExact(marketSource, 1))
                    source = result.input.admissionSequence
                    marketSource = result.input.marketAdmissionSequence
                } else {
                    require(result.input.marketAdmissionSequence <= marketSource)
                    if (source > 0L) require(result.input.admissionSequence <= source)
                    result.input.cancel?.let { cancellation ->
                        progress.resultForDispatch(cancellation.targetInputSequence)?.let { original ->
                            MatchingInputValidation.requireCancellationOrigin(result.input, original.input)
                        }
                    }
                }
                previous = result.resultSequence
                engine = result.engineSequenceAfter
                bytes = Math.addExact(bytes, result.canonicalBytes)
                progress.retain(result)
            }
            require(engine == restored.engine.lastEngineSequence(row.stream.marketId)) { "matching recovery event frontier differs" }
            require(source == 0L || source == row.lastSourceAdmissionSequence)
            require(appliedDispatch == row.appliedThrough && marketSource == row.lastSourceMarketAdmissionSequence)
            require(bytes == row.resultBytes && bytes <= local.maxResultBytes)
            progress.appliedThrough = row.appliedThrough
            progress.lastSourceAdmissionSequence = row.lastSourceAdmissionSequence
            progress.lastSourceMarketAdmissionSequence = row.lastSourceMarketAdmissionSequence
            progress.resultIssued = row.resultIssued
            progress.fundsSettledThrough = row.fundsSettledThrough
            progress.settledDispatchThrough = row.settledDispatchThrough
            progress.settledEngineSequence = row.settledEngineSequence
            progress.resultBytes = bytes
            restored.resultEntries = Math.addExact(restored.resultEntries, row.outstanding.size)
            restored.resultBytes = Math.addExact(restored.resultBytes, bytes)
        }
        for (input in saved.active) {
            MatchingInputValidation.requireValid(configuration, input)
            require(!input.isCancellation) { "active matching origin cannot be a cancellation" }
            val progress = restored.markets.getValue(input.stream.marketId)
            require(input.dispatchSequence <= progress.appliedThrough && input.admissionSequence <= progress.lastSourceAdmissionSequence)
            require(input.marketAdmissionSequence <= progress.lastSourceMarketAdmissionSequence)
            require(restored.active.put(input.stream.marketId to input.order.orderId, input) == null)
            progress.resultForDispatch(input.dispatchSequence)?.let { require(it.input == input) }
            progress.trackExpiration(input)
            val charge = MatchingResultCharge.active(input)
            progress.activeOrders = Math.addExact(progress.activeOrders, 1)
            progress.activeBytes = Math.addExact(progress.activeBytes, charge)
            restored.activeBytes = Math.addExact(restored.activeBytes, charge)
        }
        for (row in saved.streams) {
            val progress = restored.markets.getValue(row.stream.marketId)
            val local = configuration.limits.marketLimits.getValue(row.stream.marketId)
            require(progress.activeOrders == row.activeOrders && progress.activeBytes == row.activeBytes)
            require(progress.activeOrders <= local.maxActiveOrders && progress.activeBytes <= local.maxActiveBytes)
            val book = restored.engine.restingOrders(row.stream.marketId)
            require(book.size == progress.activeOrders)
            var previous: RestingOrderSnapshot? = null
            for (order in book) {
                val original = requireNotNull(restored.active[row.stream.marketId to order.orderId]) { "missing matching active origin" }
                requireBookOrigin(order, original)
                previous?.let { prior ->
                    if (prior.side == order.side && prior.price == order.price) {
                        require(
                            restored.active.getValue(row.stream.marketId to prior.orderId).marketAdmissionSequence <
                                original.marketAdmissionSequence,
                        ) { "matching recovery FIFO differs" }
                    }
                }
                previous = order
            }
            validateSuffix(row, book, restored.active)
        }
        require(
            saved.active
                .map { it.stream to it.dispatchSequence }
                .distinct()
                .size == saved.active.size,
        )
        require(
            saved.resultEntries == restored.resultEntries && saved.resultBytes == restored.resultBytes &&
                saved.activeOrders == restored.active.size &&
                saved.activeBytes == restored.activeBytes,
        )
        require(
            saved.resultEntries <= configuration.limits.maxResultEntries && saved.resultBytes <= configuration.limits.maxResultBytes &&
                saved.activeBytes <= configuration.limits.maxActiveBytes,
        )
    }

    /** 현재 주문장에서 미정산 suffix를 되감아 각 결과를 다시 계산한다. 외부 자금이나 실제 실행 owner는 변경하지 않는다. */
    private fun validateSuffix(
        row: MatchingStreamRecovery,
        book: List<RestingOrderSnapshot>,
        active: Map<Pair<MarketId, OrderId>, FundsOrderDispatch>,
    ) {
        val remaining = book.associate { it.orderId to it.remainingQuantity }.toMutableMap()
        val origins = active.filterKeys { it.first == row.stream.marketId }.mapKeys { it.key.second }.toMutableMap()
        for (result in row.outstanding.asReversed()) {
            if (result.input.isCancellation || result.outcome == MatchingOutcome.EXPIRED) {
                require(result.input.order.orderId !in remaining) { "removed or rejected target remains active" }
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    val effect = result.effects.single()
                    remaining[effect.orderId] = requireNotNull(effect.beforeQuantity)
                    origins[effect.orderId] = effect.origin
                }
                continue
            }
            if (result.outcome == MatchingOutcome.NOT_EXECUTED) {
                require(result.input.order.orderId !in remaining)
                continue
            }
            for (effect in result.effects) {
                if (effect.disposition == MatchingOrderDisposition.RESTING) {
                    require(remaining[effect.orderId] == effect.afterQuantity && origins[effect.orderId] == effect.origin) {
                        "matching recovery effect tail differs"
                    }
                } else {
                    require(effect.orderId !in remaining) { "terminal matching effect remains active" }
                }
            }
            val taker = result.effects.first()
            remaining.remove(taker.orderId)
            origins.remove(taker.orderId)
            for (effect in result.effects.drop(1)) {
                remaining[effect.orderId] = requireNotNull(effect.beforeQuantity)
                origins[effect.orderId] = effect.origin
            }
        }
        val prefixOrigins = origins.values.toList()
        val settledAdmissions =
            Math.subtractExact(
                row.lastSourceMarketAdmissionSequence,
                row.outstanding.count { it.dispatchedInput?.isCancellation == false }.toLong(),
            )
        require(prefixOrigins.map { it.dispatchSequence }.distinct().size == prefixOrigins.size) {
            "matching recovery prefix input identity differs"
        }
        require(prefixOrigins.map { it.marketAdmissionSequence }.distinct().size == prefixOrigins.size) {
            "matching recovery prefix admission identity differs"
        }
        val beforeOrders =
            prefixOrigins
                .sortedWith(
                    compareBy<FundsOrderDispatch> { if (it.order.side == Side.BUY) 0 else 1 }
                        .thenComparator { left, right ->
                            if (left.order.side ==
                                Side.BUY
                            ) {
                                requireNotNull(right.order.price).compareTo(requireNotNull(left.order.price))
                            } else {
                                requireNotNull(left.order.price).compareTo(requireNotNull(right.order.price))
                            }
                        }.thenBy { it.marketAdmissionSequence },
                ).map { origin ->
                    require(origin.dispatchSequence <= row.settledDispatchThrough)
                    require(origin.marketAdmissionSequence <= settledAdmissions) { "matching recovery prefix admission is not issued" }
                    MatchingCheckpoint.Order(
                        origin.order.orderId,
                        origin.order.userId,
                        origin.order.side,
                        requireNotNull(origin.order.price),
                        requireNotNull(origin.order.quantity),
                        remaining.getValue(origin.order.orderId),
                    )
                }
        val engine = MatchingEngine()
        if (row.settledEngineSequence ==
            0L
        ) {
            require(beforeOrders.isEmpty())
        } else {
            engine.restoreActiveCheckpoint(
                MatchingCheckpoint(listOf(MatchingCheckpoint.Market(row.stream.marketId, row.settledEngineSequence, beforeOrders))),
            )
        }
        var expiryFloor = 0L
        for (result in row.outstanding) {
            val expiredAt = result.expiredAtEpochMillis
            if (expiredAt != null) {
                require(expiredAt >= expiryFloor) { "matching recovery expiry time regressed" }
                expiryFloor = expiredAt
            }
            val expiration = result.outcome == MatchingOutcome.EXPIRED
            if (expiration) {
                val next =
                    origins.values.asSequence().filter { it.order.expiresAtEpochMillis != null }.minWithOrNull(
                        Progress.expirationOrder,
                    )
                require(next == result.input) { "matching recovery expiry is not the next due order" }
            } else if (expiryFloor > 0L) {
                require(origins.values.none { origin -> origin.order.expiresAtEpochMillis?.let { it <= expiryFloor } == true }) {
                    "matching recovery applied an input before clearing due orders"
                }
            }
            if (result.input.isCancellation || expiration) {
                val command =
                    if (expiration) {
                        MatchingInputValidation.expirationCommand(result.input)
                    } else {
                        MatchingInputValidation.cancelCommand(result.input)
                    }
                val plan = engine.prepareCancel(command)
                require(plan.events == result.events) { "matching recovery removal differs from its book prefix" }
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    val effect = result.effects.single()
                    require(origins[effect.orderId] == effect.origin) { "matching recovery cancellation origin differs" }
                    origins.remove(effect.orderId)
                } else {
                    require(result.input.order.orderId !in origins)
                }
                engine.apply(plan)
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    engine.releaseTerminalOrderIdentity(row.stream.marketId, result.input.order.orderId)
                }
                continue
            }
            if (result.outcome == MatchingOutcome.NOT_EXECUTED) {
                if (result.reason != MatchingNotExecutedReason.EXPIRED) validateRejection(result, engine, origins)
                continue
            }
            val plan = engine.prepareSubmit(MatchingInputValidation.command(result.input))
            require(plan.events == result.events) { "matching recovery result does not match its book prefix" }
            val expected = effects(result.input, plan, origins::get)
            require(expected == result.effects) { "matching recovery effects differ" }
            engine.apply(plan)
            for (effect in expected) {
                if (effect.disposition ==
                    MatchingOrderDisposition.RESTING
                ) {
                    origins[effect.orderId] = effect.origin
                } else {
                    origins.remove(effect.orderId)
                }
                if (effect.disposition == MatchingOrderDisposition.TERMINAL ||
                    effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.IOC_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.FOK_TERMINATED
                ) {
                    engine.releaseTerminalOrderIdentity(row.stream.marketId, effect.orderId)
                }
            }
        }
        require(engine.restingOrders(row.stream.marketId) == book)
    }

    private fun validateRejection(
        result: MatchingResultEnvelope,
        engine: MatchingEngine,
        origins: Map<OrderId, FundsOrderDispatch>,
    ) {
        val limit = minOf(configuration.limits.maxResultEvents.toLong(), configuration.limits.maxSingleResultBytes / 32).toInt()
        val prepared = engine.prepareSubmitBounded(MatchingInputValidation.command(result.input), limit)
        require(prepared !is BoundedSubmitPreparation.SequenceExhausted) { "exhausted input cannot issue a rejection result" }
        val plan = (prepared as? BoundedSubmitPreparation.Prepared)?.plan
        val candidate =
            plan?.let {
                MatchingResultEnvelope(
                    result.stream,
                    result.resultSequence,
                    result.input,
                    MatchingOutcome.MATCHED,
                    null,
                    result.engineSequenceBefore,
                    it.lastEngineSequence,
                    it.events,
                    effects(result.input, it, origins::get),
                )
            }
        val tooLarge = candidate == null || configuration.exceedsResultBudget(candidate)
        if (result.reason == MatchingNotExecutedReason.RESULT_TOO_LARGE) {
            require(tooLarge) { "result-too-large rejection fits the permanent budget" }
            return
        }
        require(!tooLarge) { "active-order rejection conceals an oversized result" }
        val removed = candidate.effects.drop(1).filter { it.disposition == MatchingOrderDisposition.TERMINAL }
        val add = candidate.effects.first().disposition == MatchingOrderDisposition.RESTING
        val afterCount = origins.size.toLong() - removed.size + (if (add) 1 else 0)
        var afterBytes = 0L
        for (origin in origins.values) afterBytes = Math.addExact(afterBytes, MatchingResultCharge.active(origin))
        for (effect in removed) afterBytes = Math.subtractExact(afterBytes, MatchingResultCharge.active(effect.origin))
        if (add) afterBytes = Math.addExact(afterBytes, MatchingResultCharge.active(result.input))
        val local = configuration.limits.marketLimits.getValue(result.input.stream.marketId)
        var otherCount = 0L
        var otherBytes = 0L
        for ((market, limits) in configuration.limits.marketLimits) {
            if (market != result.input.stream.marketId) {
                otherCount = Math.addExact(otherCount, minOf(limits.maxActiveOrders, configuration.limits.maxActiveOrders).toLong())
                otherBytes = Math.addExact(otherBytes, minOf(limits.maxActiveBytes, configuration.limits.maxActiveBytes))
            }
        }
        // 서로 다른 정산 frontier의 snapshot만으로 다른 마켓의 당시 점유를 알아낼 수는 없다.
        // 로컬 초과를 확인하거나, 고정된 다른 마켓 한도상 공통 초과가 가능한지까지만 검사한다.
        require(
            afterCount > local.maxActiveOrders || afterBytes > local.maxActiveBytes ||
                afterCount > configuration.limits.maxActiveOrders - otherCount ||
                afterBytes > configuration.limits.maxActiveBytes - otherBytes,
        ) { "active-order rejection cannot exceed configured capacity" }
    }

    private fun requireBookOrigin(
        order: RestingOrderSnapshot,
        input: FundsOrderDispatch,
    ) {
        require(
            order.orderId == input.order.orderId && order.userId == input.order.userId && order.side == input.order.side &&
                order.price == input.order.price &&
                order.originalQuantity == input.order.quantity,
        )
        require(input.order.timeInForce == TimeInForce.GTC || input.order.timeInForce == TimeInForce.GTD) {
            "only GTC or GTD may rest in the order book"
        }
        require(order.remainingQuantity.value > 0 && order.remainingQuantity <= input.order.quantity)
        configuration.context(input.stream.marketId).market.requireOrderUnits(order.price, order.remainingQuantity)
    }

    private fun matched(
        state: Data,
        input: FundsOrderDispatch,
        plan: SubmitOrderPlan,
        before: Long,
        resultSequence: Long,
    ): MatchingResultEnvelope =
        MatchingResultEnvelope(
            configuration.resultStream(input.stream.marketId),
            resultSequence,
            input,
            MatchingOutcome.MATCHED,
            null,
            before,
            plan.lastEngineSequence,
            plan.events,
            effects(input, plan) { orderId -> state.active[input.stream.marketId to orderId] },
        )

    private inline fun effects(
        input: FundsOrderDispatch,
        plan: SubmitOrderPlan,
        originFor: (OrderId) -> FundsOrderDispatch?,
    ): List<MatchingOrderEffect> {
        var remaining = input.order.quantity?.value
        val makers =
            plan.fills.map { fill ->
                val origin = checkNotNull(originFor(fill.orderId))
                check(
                    origin.order.userId == fill.userId && origin.order.side == fill.side && origin.order.price == fill.price &&
                        origin.order.quantity == fill.originalQuantity,
                )
                remaining = remaining?.let { quantity -> Math.subtractExact(quantity, fill.filledQuantity.value) }
                val after = Math.subtractExact(fill.remainingQuantity.value, fill.filledQuantity.value)
                MatchingOrderEffect(
                    origin,
                    fill.remainingQuantity,
                    Quantity(after),
                    if (after ==
                        0L
                    ) {
                        MatchingOrderDisposition.TERMINAL
                    } else {
                        MatchingOrderDisposition.RESTING
                    },
                )
            }
        return listOf(
            MatchingOrderEffect(
                input,
                input.order.quantity,
                remaining?.let(::Quantity),
                when (plan.events.lastOrNull()) {
                    is MarketOrderTerminated -> MatchingOrderDisposition.MARKET_TERMINATED
                    is LimitIocTerminated -> MatchingOrderDisposition.IOC_TERMINATED
                    is LimitFokTerminated -> MatchingOrderDisposition.FOK_TERMINATED
                    else -> if (remaining == 0L) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING
                },
            ),
        ) +
            makers
    }

    private fun rejected(
        input: FundsOrderDispatch,
        before: Long,
        resultSequence: Long,
        reason: MatchingNotExecutedReason,
        expiredAt: Long? = null,
    ): MatchingResultEnvelope =
        MatchingResultEnvelope(
            configuration.resultStream(input.stream.marketId),
            resultSequence,
            input,
            MatchingOutcome.NOT_EXECUTED,
            reason,
            before,
            before,
            emptyList(),
            listOf(MatchingOrderEffect(input, input.order.quantity, input.order.quantity, MatchingOrderDisposition.NOT_EXECUTED)),
            expiredAtEpochMillis = expiredAt,
        )

    private fun usable(): Data {
        check(!isBlocked) { "matching owner is blocked" }
        return checkNotNull(data) { "matching owner is not initialized" }
    }

    private inline fun mutate(block: () -> Unit) {
        try {
            block()
        } catch (failure: Throwable) {
            isBlocked = true
            invalidateCommittedResults()
            throw failure
        }
    }

    private fun next(value: Long): Long? = if (value == Long.MAX_VALUE) null else value + 1
}
