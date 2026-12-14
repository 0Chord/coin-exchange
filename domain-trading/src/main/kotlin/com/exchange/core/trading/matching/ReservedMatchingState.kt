package com.exchange.core.trading.matching

import com.exchange.core.common.MarketId
import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.trading.history.query.QueryFactsAck
import com.exchange.core.trading.history.query.QueryFactsAckStatus
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.history.query.QueryFactsRead
import com.exchange.core.trading.history.query.QueryFactsReadStatus
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeReply
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.MatchingRoleRecoveryState
import com.exchange.core.trading.protocol.MatchingStreamRecovery
import com.exchange.core.trading.protocol.ValidatedDispatch
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultAck
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.protocol.result.MatchingResultCharge
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.execution.InitializationReceipt
import com.exchange.core.trading.request.execution.TradingLifecycle

/** 단일 서비스 스레드에서 입력 prefix·주문장·결과 전달 의무를 함께 변경하는 매칭 소유자다. */
class ReservedMatchingState(
    val configuration: MatchingIntakeConfiguration,
    directResultReads: Boolean = false,
) {
    private val writer = MatchingWriter(configuration)
    private val submission = MatchingSubmission(writer)
    private val cancellation = MatchingCancellation(writer)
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
    private var data: MatchingData? = null
    val isBlocked: Boolean get() = writer.isBlocked
    val lifecycle: TradingLifecycle get() =
        when {
            isBlocked -> TradingLifecycle.QUARANTINED
            data == null -> TradingLifecycle.UNINITIALIZED
            else -> TradingLifecycle.RUNNING
        }

    fun initialize(): InitializationReceipt {
        check(!isBlocked) { "matching owner is blocked" }
        if (data != null) return InitializationReceipt.ALREADY_INITIALIZED
        data = MatchingData(configuration, ringCapacity)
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
        val next = nextSequenceOrNull(progress.appliedThrough)
        if (next == null) return MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
        if (input.dispatchSequence != next) return MatchingIntakeReply(MatchingIntakeStatus.GAP, expectedSequence = next)

        val validated: ValidatedDispatch
        try {
            validated = ValidatedDispatch.from(configuration, input)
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
        val resultSequence = nextSequenceOrNull(progress.resultIssued)
        val reply =
            when {
                before == Long.MAX_VALUE || resultSequence == null -> MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
                nextDeadline != null && nextDeadline <= matchingTime -> MatchingIntakeReply(MatchingIntakeStatus.BUSY)
                input.isCancellation -> cancellation.apply(state, progress, input, before, resultSequence)
                else -> submission.apply(state, progress, validated, matchingTime, before, resultSequence)
            }
        return if (expirations.isEmpty()) reply else reply.copy(expirations = expirations)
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
        state: MatchingData,
        timestamp: Long,
    ): Long = if (configuration.inputContractVersion == 2) state.observeTime(timestamp) else 0L

    private fun expireDue(
        state: MatchingData,
        progress: MatchingProgress,
        matchingTime: Long,
    ): List<MatchingResultEnvelope> {
        var origin = progress.nextExpiration() ?: return emptyList()
        if (checkNotNull(origin.order.expiresAtEpochMillis) > matchingTime) return emptyList()
        val expirations = ArrayList<MatchingResultEnvelope>()
        while (checkNotNull(origin.order.expiresAtEpochMillis) <= matchingTime) {
            val before = state.engine.lastEngineSequence(origin.stream.marketId)
            val resultSequence = nextSequenceOrNull(progress.resultIssued) ?: break
            if (before == Long.MAX_VALUE) break
            val reply = cancellation.apply(state, progress, origin, before, resultSequence, expiredAt = matchingTime)
            if (reply.status == MatchingIntakeStatus.BUSY) break
            expirations += checkNotNull(reply.result)
            origin = progress.nextExpiration() ?: break
        }
        return expirations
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
        writer.mutate { reply = retained.acknowledge(consumerId, stream.marketId, through) }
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
        val previous = writer.publishedResults
        if (previous != null && previous.progress === progress && previous.settled == progress.fundsSettledThrough &&
            previous.issued == progress.resultIssued
        ) {
            return
        }
        writer.publishedResults = MatchingWriter.PublishedResults(progress, progress.fundsSettledThrough, progress.resultIssued)
    }

    fun invalidateCommittedResults() {
        writer.publishedResults = null
    }

    fun hasCommittedResultAt(
        stream: MatchingResultStream,
        sequence: Long,
    ): Boolean {
        if (stream != directStream) return false
        val published = writer.publishedResults ?: return false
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
            val published = writer.publishedResults ?: return null
            if (fromSequence > published.issued && fromSequence != nextSequenceOrNull(published.issued)) return null
            val page = readResultPage(published.progress, fromSequence, maxEntries, maxBytes, published.settled, published.issued)
            if (page != null && writer.publishedResults === published) return page
        }
        return null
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
        writer.mutate {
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
            val restored = MatchingData(configuration, ringCapacity)
            restored.observeTime(saved.lastMatchingTimeEpochMillis)
            MatchingRecovery(configuration, ringCapacity).restore(saved, restored)
            data = restored
        } catch (failure: Throwable) {
            writer.failStop()
            throw failure
        }
    }

    private fun usable(): MatchingData {
        check(!isBlocked) { "matching owner is blocked" }
        return checkNotNull(data) { "matching owner is not initialized" }
    }
}
