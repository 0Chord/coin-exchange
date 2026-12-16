package com.exchange.core.trading.matching

import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingResultValidation
import com.exchange.core.trading.protocol.MatchingRoleRecoveryState
import com.exchange.core.trading.protocol.MatchingStreamRecovery
import com.exchange.core.trading.protocol.ValidatedDispatch
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultCharge

internal class MatchingRecovery(
    private val configuration: MatchingIntakeConfiguration,
    private val ringCapacity: Int,
) {
    private val replay = MatchingSuffixReplay(configuration)

    fun restore(
        saved: MatchingRoleRecoveryState,
        restored: MatchingData,
    ) {
        validateRecovery(saved, restored)
        restoreQueryResults(saved, restored)
    }

    private fun restoreQueryResults(
        saved: MatchingRoleRecoveryState,
        restored: MatchingData,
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
                MatchingResultValidation.requireResult(configuration, result)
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
                replay.validateSuffix(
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
        restored: MatchingData,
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
        for (row in saved.streams) restoreStream(row, restored)
        restoreActiveOrders(saved, restored)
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

    private fun restoreStream(
        row: MatchingStreamRecovery,
        restored: MatchingData,
    ) {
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
            MatchingResultValidation.requireResult(configuration, result)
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

    private fun restoreActiveOrders(
        saved: MatchingRoleRecoveryState,
        restored: MatchingData,
    ) {
        for (input in saved.active) {
            val validated = ValidatedDispatch.from(configuration, input)
            require(!input.isCancellation) { "active matching origin cannot be a cancellation" }
            val progress = restored.markets.getValue(input.stream.marketId)
            require(input.dispatchSequence <= progress.appliedThrough && input.admissionSequence <= progress.lastSourceAdmissionSequence)
            require(input.marketAdmissionSequence <= progress.lastSourceMarketAdmissionSequence)
            restored.active.add(validated)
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
                val original = requireNotNull(restored.active[row.stream.marketId, order.orderId]) { "missing matching active origin" }
                requireBookOrigin(order, original)
                previous?.let { prior ->
                    if (prior.side == order.side && prior.price == order.price) {
                        require(
                            requireNotNull(restored.active[row.stream.marketId, prior.orderId]).marketAdmissionSequence <
                                original.marketAdmissionSequence,
                        ) { "matching recovery FIFO differs" }
                    }
                }
                previous = order
            }
            replay.validateSuffix(row, book, restored.active)
        }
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
        require(input.order.canRest()) {
            "only GTC or GTD may rest in the order book"
        }
        require(order.remainingQuantity.value > 0 && order.remainingQuantity <= order.originalQuantity)
        configuration.context(input.stream.marketId).market.requireOrderUnits(order.price, order.remainingQuantity)
    }
}
