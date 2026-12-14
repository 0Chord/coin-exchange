package com.exchange.core.trading.funding.state

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.protocol.MatchingResultValidation
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.LiveOrderPhase

/** 금융 소유자의 변경 경계 안에서만 갱신하는 정산 prefix와 제한된 비교 원문이다. */
internal class FundsResultData(
    private val configuration: FundsDispatchConfiguration,
    val limits: FundsResultLimits,
) {
    private class Progress(
        val stream: MatchingResultStream,
    ) {
        var resultThrough = 0L
        var settledEngineSequence = 0L
        var retiredThrough = 0L
        var retiredEngineSequence = 0L
        var receiptEntries = 0
        var receiptBytes = 0L
        var settledMarketAdmissionSequence = 0L
        var retiredMarketAdmissionSequence = 0L
        var settledDispatchThrough = 0L
        var retiredDispatchThrough = 0L
    }

    private val markets =
        configuration.assignments.associate { assignment ->
            val source = configuration.stream(assignment.marketId)
            val stream =
                MatchingResultStream(
                    source.matchingLineage,
                    source.fundsLineage,
                    source.marketId,
                    source.ownershipEpoch,
                    source.configurationVersion,
                )
            assignment.marketId to Progress(stream)
        }
    private val receipts = linkedMapOf<Pair<MarketId, Long>, FundsResultReceipt>()
    private var receiptBytes = 0L

    init {
        limits.snapshotByteUpperBound(configuration)
    }

    fun stream(market: MarketId): MatchingResultStream = markets.getValue(market).stream

    fun matches(stream: MatchingResultStream): Boolean = markets[stream.marketId]?.stream == stream

    fun through(market: MarketId): Long = markets.getValue(market).resultThrough

    fun dispatchedThrough(market: MarketId): Long = markets.getValue(market).settledDispatchThrough

    fun engine(market: MarketId): Long = markets.getValue(market).settledEngineSequence

    fun ack(market: MarketId): MatchingFundsSettledAck =
        MatchingFundsSettledAck(stream(market), through(market), configuration.context(market))

    fun repeated(result: MatchingResultEnvelope): FundsResultStatus? {
        val progress = markets.getValue(result.stream.marketId)
        if (result.resultSequence > progress.resultThrough) return null
        val previous = receipts[result.stream.marketId to result.resultSequence]
        return when {
            previous == null -> FundsResultStatus.PRUNED
            previous.result == result -> FundsResultStatus.DUPLICATE
            else -> FundsResultStatus.CONTENT_CONFLICT
        }
    }

    fun record(receipt: FundsResultReceipt) {
        val result = receipt.result
        val market = result.stream.marketId
        val progress = markets.getValue(market)
        check(progress.resultThrough < Long.MAX_VALUE && result.resultSequence == progress.resultThrough + 1)
        check(result.engineSequenceBefore == progress.settledEngineSequence)
        val dispatch = result.dispatchedInput
        if (dispatch != null) check(dispatch.dispatchSequence == Math.addExact(progress.settledDispatchThrough, 1L))
        val charge = receipt.canonicalBytes
        while (progress.receiptEntries >= limits.maxMarketReceiptEntries || charge > limits.maxMarketReceiptBytes - progress.receiptBytes) {
            val first = market to Math.addExact(progress.retiredThrough, 1L)
            retire(first)
        }
        while (receipts.size >= limits.maxReceiptEntries || charge > limits.maxReceiptBytes - receiptBytes) {
            retire(receipts.entries.first().key)
        }
        check(receipts.put(market to result.resultSequence, receipt) == null)
        receiptBytes = Math.addExact(receiptBytes, charge)
        progress.receiptBytes = Math.addExact(progress.receiptBytes, charge)
        progress.receiptEntries++
        progress.resultThrough = result.resultSequence
        progress.settledEngineSequence = result.engineSequenceAfter
        if (dispatch != null) {
            progress.settledDispatchThrough = dispatch.dispatchSequence
            if (!dispatch.isCancellation) progress.settledMarketAdmissionSequence = dispatch.marketAdmissionSequence
        }
    }

    private fun retire(key: Pair<MarketId, Long>) {
        val receipt = checkNotNull(receipts.remove(key))
        val progress = markets.getValue(key.first)
        check(progress.retiredThrough < Long.MAX_VALUE && key.second == progress.retiredThrough + 1)
        val charge = receipt.canonicalBytes
        progress.retiredThrough = key.second
        progress.retiredEngineSequence = receipt.result.engineSequenceAfter
        receipt.result.dispatchedInput?.let { dispatch ->
            progress.retiredDispatchThrough = dispatch.dispatchSequence
            if (!dispatch.isCancellation) progress.retiredMarketAdmissionSequence = dispatch.marketAdmissionSequence
        }
        progress.receiptEntries--
        progress.receiptBytes -= charge
        receiptBytes -= charge
    }

    fun snapshot(): FundsResultRecoveryState =
        FundsResultRecoveryState(
            limits,
            configuration.manifest.markets.map { context ->
                val progress = markets.getValue(context.market.marketId)
                FundsResultStreamRecovery(
                    stream(context.market.marketId),
                    progress.resultThrough,
                    progress.settledEngineSequence,
                    progress.retiredThrough,
                    progress.retiredEngineSequence,
                    progress.receiptEntries,
                    progress.receiptBytes,
                    progress.settledMarketAdmissionSequence,
                    progress.retiredMarketAdmissionSequence,
                    progress.settledDispatchThrough,
                    progress.retiredDispatchThrough,
                )
            },
            receipts.values.toList(),
            receiptBytes,
        )

    fun restore(
        saved: FundsResultRecoveryState,
        financial: BoundedFundingRecoveryState,
        dispatch: FundsDispatchSnapshot,
    ) {
        require(saved.limits == limits)
        require(saved.streams.size == markets.size && saved.streams.map { it.stream.marketId }.toSet() == markets.keys)
        require(saved.receipts.size <= limits.maxReceiptEntries && saved.receiptBytes in 0..limits.maxReceiptBytes)
        // v1에는 신규 승인과 결과 순번이 같다. 저장하지 않던 추가 필드는 기존 경계에서 유도한다.
        val streams =
            if (configuration.inputContractVersion == 1) {
                saved.streams.map {
                    it.copy(settledMarketAdmissionSequence = it.resultThrough, retiredMarketAdmissionSequence = it.retiredThrough)
                }
            } else {
                saved.streams
            }
        val financialMarkets = financial.markets.associateBy { it.marketId }
        val dispatchMarkets = dispatch.streams.associateBy { it.stream.marketId }
        val cursors =
            streams.associate { entry ->
                val market = entry.stream.marketId
                val finance = requireNotNull(financialMarkets[market])
                val delivery = requireNotNull(dispatchMarkets[market])
                validateStream(entry, finance.executedThrough, delivery.matchingAppliedThrough)
                market to ResultRecoveryCursor(entry)
            }
        validateReceipts(saved, financial, cursors)

        for (entry in streams) {
            val progress = markets.getValue(entry.stream.marketId)
            progress.resultThrough = entry.resultThrough
            progress.settledEngineSequence = entry.settledEngineSequence
            progress.retiredThrough = entry.retiredThrough
            progress.retiredEngineSequence = entry.retiredEngineSequence
            progress.receiptEntries = entry.receiptEntries
            progress.receiptBytes = entry.receiptBytes
            progress.settledMarketAdmissionSequence = entry.settledMarketAdmissionSequence
            progress.retiredMarketAdmissionSequence = entry.retiredMarketAdmissionSequence
            progress.settledDispatchThrough = entry.settledDispatchThrough
            progress.retiredDispatchThrough = entry.retiredDispatchThrough
        }
        for (receipt in saved.receipts) {
            val key = receipt.result.stream.marketId to receipt.result.resultSequence
            require(receipts.put(key, receipt) == null)
        }
        receiptBytes = saved.receiptBytes
    }

    private fun validateStream(
        entry: FundsResultStreamRecovery,
        executedThrough: Long,
        matchingAppliedThrough: Long,
    ) {
        require(matches(entry.stream))
        require(
            entry.settledMarketAdmissionSequence == executedThrough &&
                entry.settledDispatchThrough in entry.settledMarketAdmissionSequence..matchingAppliedThrough &&
                entry.resultThrough >= entry.settledDispatchThrough,
        )
        require(entry.retiredMarketAdmissionSequence in 0..entry.settledMarketAdmissionSequence)
        require(entry.retiredDispatchThrough in entry.retiredMarketAdmissionSequence..entry.settledDispatchThrough)
        require(entry.retiredDispatchThrough <= entry.retiredThrough)
        require(entry.resultThrough - entry.settledDispatchThrough <= entry.settledMarketAdmissionSequence)
        require(entry.retiredThrough - entry.retiredDispatchThrough <= entry.retiredMarketAdmissionSequence)
        if (configuration.inputContractVersion == 1) {
            require(entry.settledDispatchThrough == entry.resultThrough && entry.retiredDispatchThrough == entry.retiredThrough)
        }
        if (entry.retiredThrough == entry.resultThrough) {
            require(entry.retiredMarketAdmissionSequence == entry.settledMarketAdmissionSequence)
            require(entry.retiredDispatchThrough == entry.settledDispatchThrough)
        }
        require(entry.retiredThrough in 0..entry.resultThrough)
        require(entry.settledEngineSequence >= 0 && entry.retiredEngineSequence in 0..entry.settledEngineSequence)
        require(entry.resultThrough != 0L || entry.settledEngineSequence == 0L)
        require(entry.retiredThrough != 0L || entry.retiredEngineSequence == 0L)
        require(entry.resultThrough - entry.retiredThrough == entry.receiptEntries.toLong())
        require(entry.receiptEntries in 0..limits.maxMarketReceiptEntries && entry.receiptBytes in 0..limits.maxMarketReceiptBytes)
        if (entry.retiredThrough == entry.resultThrough) require(entry.retiredEngineSequence == entry.settledEngineSequence)
    }

    private fun validateReceipts(
        saved: FundsResultRecoveryState,
        financial: BoundedFundingRecoveryState,
        cursors: Map<MarketId, ResultRecoveryCursor>,
    ) {
        val latestEffects = linkedMapOf<Pair<MarketId, OrderId>, MatchingOrderEffect>()
        val seenAdmissions = hashSetOf<Long>()
        var totalBytes = 0L
        for (receipt in saved.receipts) {
            val result = receipt.result
            require(matches(result.stream))
            val market = result.stream.marketId
            val cursor = cursors.getValue(market)
            cursor.requireNext(result)
            requireResult(result)
            require(result.input.admissionSequence in 1..financial.lastAdmissionSequence)
            cursor.advance(result, seenAdmissions)
            totalBytes = Math.addExact(totalBytes, result.canonicalBytes)
            for (effect in result.effects) {
                val key = market to effect.orderId
                latestEffects[key]?.let { previousEffect ->
                    require(previousEffect.disposition == MatchingOrderDisposition.RESTING) { "terminal result order reappeared" }
                    require(previousEffect.origin == effect.origin && previousEffect.afterQuantity == effect.beforeQuantity) {
                        "retained result quantities are not contiguous"
                    }
                }
                latestEffects[key] = effect
            }
        }
        require(totalBytes == saved.receiptBytes)
        cursors.values.forEach(ResultRecoveryCursor::requireComplete)
        val liveByOrder = financial.liveOrders.associateBy { it.order.marketId to it.order.orderId }
        for ((key, effect) in latestEffects) {
            val live = liveByOrder[key]
            if (effect.disposition == MatchingOrderDisposition.RESTING) {
                // 한 stream의 연속 보존 구간 안에서 이 주문에 적용한 마지막 효과다.
                require(live != null && live.phase == LiveOrderPhase.RESTING)
                requireFundsOriginal(effect.origin, live)
                require(live.reservation.remainingQuantity == effect.afterQuantity)
            } else {
                require(live == null) { "terminal retained effect has a live financial order" }
            }
        }
    }

    fun requireResult(result: MatchingResultEnvelope): Int =
        MatchingResultValidation.requireResult(
            configuration.manifest,
            stream(result.stream.marketId),
            configuration.stream(result.stream.marketId),
            configuration.context(result.stream.marketId),
            limits.maxResultEvents,
            limits.maxSingleResultBytes,
            result,
            configuration.inputContractVersion,
        )
}
