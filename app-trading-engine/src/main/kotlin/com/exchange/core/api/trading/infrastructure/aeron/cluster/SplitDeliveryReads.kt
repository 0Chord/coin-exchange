package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.DispatchReadQuery
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.ResultReadQuery
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.util.concurrent.CompletableFuture

/** 리더 세대마다 전달 요청과 읽기 전용 페이지를 관리한다. 역할이 바뀌면 대기 중인 요청도 만료한다. */
internal class SplitDeliveryReads(
    private val node: SplitTradingSession,
    private val onDeliveryGeneration: (() -> Unit)?,
) : FundsDispatchSource,
    MatchingResultSource {
    private var generationCounter = 0L
    private val reads = ArrayDeque<DispatchReadQuery>()
    private val resultReads = ArrayDeque<ResultReadQuery>()

    @Volatile
    private var generation: Long? = null

    @Volatile
    private var expirationDeadline: Long? = null

    override fun activeGeneration(): Long? = if (node.role == TradingServiceRole.FUNDS) generation else null

    override fun activeResultGeneration(): Long? =
        if (node.role == TradingServiceRole.MATCHING &&
            node.resultDeliveryEnabled
        ) {
            generation
        } else {
            null
        }

    override fun hasResultAt(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
    ): Boolean =
        node.directResultReads && activeResultGeneration() == generation &&
            checkNotNull(node.matching).hasCommittedResultAt(stream, fromSequence) && activeResultGeneration() == generation

    override fun expirationDeadline(generation: Long): Long? = if (activeResultGeneration() == generation) expirationDeadline else null

    fun publishMatchingResults() {
        if (generation == null) return
        val owner = node.matching ?: return
        if (node.directResultReads) owner.publishCommittedResults()
        val deadline = owner.nextExpirationEpochMillis()
        if (expirationDeadline != deadline) {
            expirationDeadline = deadline
            onDeliveryGeneration?.invoke()
        }
    }

    override fun readDispatch(
        generation: Long,
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<FundsDispatchRead> {
        if (node.directDispatchReads && node.tradingReady && activeGeneration() == generation &&
            maxEntries <= node.configuration.deliveryLimits.maxReadEntries && maxBytes <= node.configuration.deliveryLimits.maxReadBytes
        ) {
            val page = checkNotNull(node.funds).readCommittedDispatch(stream, fromSequence, maxEntries, maxBytes)
            if (page != null && node.tradingReady && activeGeneration() == generation) return CompletableFuture.completedFuture(page)
        }
        val result = CompletableFuture<FundsDispatchRead>()
        synchronized(reads) {
            when {
                this.generation != generation || node.role != TradingServiceRole.FUNDS -> {
                    result.completeExceptionally(IllegalStateException("자금 리더 세대가 활성 상태가 아닙니다"))
                }

                maxEntries > node.configuration.deliveryLimits.maxReadEntries ||
                    maxBytes > node.configuration.deliveryLimits.maxReadBytes -> {
                    result.completeExceptionally(IllegalArgumentException("전달 조회가 고정된 batch 한도를 넘었습니다"))
                }

                reads.size >= MAX_READ_REQUESTS -> {
                    result.completeExceptionally(IllegalStateException("전달 조회 요청 버퍼가 가득 찼습니다"))
                }

                else -> {
                    reads.addLast(DispatchReadQuery(generation, stream, fromSequence, maxEntries, maxBytes, result))
                }
            }
        }
        return result
    }

    override fun readResults(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<MatchingResultRead> {
        if (node.directResultReads && activeResultGeneration() == generation &&
            maxEntries <= node.configuration.resultDeliveryLimits.maxReadEntries &&
            maxBytes <= node.configuration.resultDeliveryLimits.maxReadBytes
        ) {
            val page = checkNotNull(node.matching).readCommittedResults(stream, fromSequence, maxEntries, maxBytes)
            if (page != null && activeResultGeneration() == generation) return CompletableFuture.completedFuture(page)
        }
        val result = CompletableFuture<MatchingResultRead>()
        synchronized(reads) {
            when {
                this.generation != generation || node.role != TradingServiceRole.MATCHING || !node.resultDeliveryEnabled -> {
                    result.completeExceptionally(IllegalStateException("매칭 리더 세대가 활성 상태가 아닙니다"))
                }

                maxEntries > node.configuration.resultDeliveryLimits.maxReadEntries ||
                    maxBytes > node.configuration.resultDeliveryLimits.maxReadBytes -> {
                    result.completeExceptionally(IllegalArgumentException("결과 조회가 고정 batch 한도를 넘었습니다"))
                }

                resultReads.size >= MAX_RESULT_READ_REQUESTS -> {
                    result.completeExceptionally(IllegalStateException("결과 조회 요청 버퍼가 가득 찼습니다"))
                }

                else -> {
                    resultReads.addLast(ResultReadQuery(generation, stream, fromSequence, maxEntries, maxBytes, result))
                }
            }
        }
        return result
    }

    fun doBackgroundWork(): Int {
        if (!node.started || node.snapshotInProgress || generation == null) return 0
        node.ensureRunning()
        if (node.role == TradingServiceRole.MATCHING) return readMatchingResults()
        var work = 0
        repeat(MAX_READ_REQUESTS) {
            val request = synchronized(reads) { if (reads.isEmpty()) null else reads.removeFirst() } ?: return work
            work++
            if (request.result.isDone) return@repeat
            if (request.generation != generation) {
                request.result.completeExceptionally(IllegalStateException("전달 조회의 리더 세대가 만료됐습니다"))
                return@repeat
            }
            try {
                request.result.complete(
                    checkNotNull(node.funds).pendingDispatch(request.stream, request.fromSequence, request.maxEntries, request.maxBytes),
                )
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
        return work
    }

    private fun readMatchingResults(): Int {
        var work = 0
        repeat(MAX_RESULT_READ_REQUESTS) {
            val request = synchronized(reads) { if (resultReads.isEmpty()) null else resultReads.removeFirst() } ?: return work
            work++
            if (request.result.isDone) return@repeat
            if (request.generation != generation) {
                request.result.completeExceptionally(IllegalStateException("결과 조회의 리더 세대가 만료됐습니다"))
                return@repeat
            }
            try {
                request.result.complete(
                    checkNotNull(node.matching).readResults(request.stream, request.fromSequence, request.maxEntries, request.maxBytes),
                )
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
        return work
    }

    fun refreshGeneration() {
        val sends = node.role == TradingServiceRole.FUNDS || (node.resultDeliveryEnabled && node.role == TradingServiceRole.MATCHING)
        if (generation == null && sends && node.started && node.targetConfigurationReady && node.liveLeader && !node.snapshotInProgress &&
            node.failure == null
        ) {
            synchronized(reads) {
                generationCounter = Math.addExact(generationCounter, 1L)
                if (node.directDispatchReads) checkNotNull(node.funds).publishCommittedDispatch()
                if (node.directResultReads) checkNotNull(node.matching).publishCommittedResults()
                expirationDeadline = node.matching?.nextExpirationEpochMillis()
                generation = generationCounter
            }
            onDeliveryGeneration?.invoke()
        }
    }

    fun invalidateGeneration(reason: String) {
        val waiting =
            synchronized(reads) {
                generation = null
                expirationDeadline = null
                if (node.directDispatchReads) checkNotNull(node.funds).invalidateCommittedDispatch()
                if (node.directResultReads) checkNotNull(node.matching).invalidateCommittedResults()
                (reads.map { it.result } + resultReads.map { it.result }).also {
                    reads.clear()
                    resultReads.clear()
                }
            }
        waiting.forEach { it.completeExceptionally(IllegalStateException(reason)) }
    }

    companion object {
        private const val MAX_RESULT_READ_REQUESTS = 4
        private const val MAX_READ_REQUESTS = 16
    }

    fun publishAppliedDispatch() {
        if (node.directDispatchReads && generation != null) {
            val owner = checkNotNull(node.funds)
            if (node.tradingReady) owner.publishCommittedDispatch() else owner.invalidateCommittedDispatch()
        }
    }
}
