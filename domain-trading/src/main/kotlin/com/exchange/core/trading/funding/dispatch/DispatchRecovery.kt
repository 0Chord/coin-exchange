package com.exchange.core.trading.funding.dispatch

import com.exchange.core.fee.FeeRemainder
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStreamSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingIdentifiers

/** 복구가 끝날 때까지 원본 스트림에 노출하지 않는 후보. */
internal class DispatchRecovery(
    private val configuration: FundsDispatchConfiguration,
    private val ringCapacity: Int,
) {
    val markets = newDispatchProgress(configuration, ringCapacity)
    var dispatchEntries = 0
        private set
    var dispatchBytes = 0L
        private set
    var activeOrders = 0
        private set
    var activeBytes = 0L
        private set

    fun restore(
        saved: FundsDispatchSnapshot,
        liveOrders: List<TradingLiveOrderSnapshot>,
        financialMarkets: List<TradingMarketProgressSnapshot>,
        approvalInputs: List<FundsOrderDispatch>,
        cancellations: List<FundsCancellationSnapshot>,
    ) {
        val liveByAdmission = liveOrders.associateBy { it.admissionSequence }
        val originals = approvalInputs.associateBy { it.admissionSequence }
        val cancelBySequence = cancellations.associateBy { it.input.stream.marketId to it.input.dispatchSequence }
        require(liveByAdmission.size == liveOrders.size) { "duplicate financial admission" }
        for (live in liveOrders) {
            if (live.phase == LiveOrderPhase.PENDING) configuration.requireInitial(live)
            require(live.reservation.status == OrderReservationStatus.ACTIVE)
            val progress = markets.getValue(live.order.marketId)
            val charge = FundsDispatchCharge.active(live.order, configuration.context(live.order.marketId))
            progress.activeOrders = Math.addExact(progress.activeOrders, 1)
            progress.activeBytes = Math.addExact(progress.activeBytes, charge)
            activeOrders = Math.addExact(activeOrders, 1)
            activeBytes = Math.addExact(activeBytes, charge)
        }
        val finances = financialMarkets.associateBy { it.marketId }
        require(finances.size == financialMarkets.size && finances.keys == markets.keys)
        require(saved.streams.size == markets.size && saved.streams.map { it.stream.marketId }.toSet() == markets.keys)
        val seenAdmissions = hashSetOf<Long>()
        for (stream in saved.streams) {
            validateProgress(stream, finances.getValue(stream.stream.marketId), liveOrders)
            val progress = markets.getValue(stream.stream.marketId)
            require(stream.outstanding.size.toLong() == stream.issued - stream.matchingAppliedThrough)
            val local = configuration.limits.marketLimits.getValue(stream.stream.marketId)
            require(stream.outstanding.size <= local.maxDispatchEntries)
            require(ringCapacity == 0 || stream.outstanding.size <= ringCapacity)
            var previous = stream.matchingAppliedThrough
            for (entry in stream.outstanding) {
                require(previous < Long.MAX_VALUE && entry.dispatchSequence == previous + 1)
                require(entry.stream == stream.stream && entry.marketAdmissionSequence in 1..entry.dispatchSequence)
                require(entry.formatVersion == configuration.inputContractVersion)
                if (configuration.inputContractVersion == 1) {
                    require(!entry.isCancellation && entry.marketAdmissionSequence == entry.dispatchSequence)
                }
                require(entry.context == configuration.context(entry.order.marketId) && entry.order.marketId == stream.stream.marketId)
                if (entry.isCancellation) {
                    require(cancelBySequence[entry.stream.marketId to entry.dispatchSequence]?.input == entry) { "orphan cancel dispatch" }
                } else {
                    val live = requireNotNull(liveByAdmission[entry.admissionSequence]) { "orphan dispatch envelope" }
                    require(
                        live.order == entry.order && live.reservation == entry.reservation &&
                            live.marketAdmissionSequence == entry.marketAdmissionSequence && seenAdmissions.add(entry.admissionSequence),
                    ) { "dispatch differs from initial financial order" }
                    originals[entry.admissionSequence]?.let { require(it == entry) { "dispatch approval differs" } }
                }
                progress.retain(entry)
                progress.dispatchBytes = Math.addExact(progress.dispatchBytes, entry.dispatchCanonicalBytes)
                dispatchEntries = Math.addExact(dispatchEntries, 1)
                dispatchBytes = Math.addExact(dispatchBytes, entry.dispatchCanonicalBytes)
                previous = entry.dispatchSequence
            }
            progress.issued = stream.issued
            progress.matchingAppliedThrough = stream.matchingAppliedThrough
            require(
                progress.dispatchBytes == stream.dispatchBytes && progress.activeOrders == stream.activeOrders &&
                    progress.activeBytes == stream.activeBytes,
            ) { "stream retention counters differ" }
            require(progress.dispatchBytes <= local.maxDispatchBytes)
            require(progress.activeOrders <= local.maxActiveOrders && progress.activeBytes <= local.maxActiveBytes)
        }
        require(
            dispatchEntries == saved.dispatchEntries && dispatchBytes == saved.dispatchBytes &&
                activeOrders == saved.activeOrders && activeBytes == saved.activeBytes,
        ) { "funds retention counters differ" }
        val limits = configuration.limits
        require(dispatchEntries <= limits.maxDispatchEntries && dispatchBytes <= limits.maxDispatchBytes)
        require(activeOrders <= limits.maxActiveOrders && activeBytes <= limits.maxActiveBytes)
    }

    private fun validateProgress(
        stream: FundsDispatchStreamSnapshot,
        financial: TradingMarketProgressSnapshot,
        liveOrders: List<TradingLiveOrderSnapshot>,
    ) {
        require(configuration.matches(stream.stream)) { "restored stream differs from fixed assignment" }
        require(stream.issued >= 0 && stream.matchingAppliedThrough in 0..stream.issued)
        require(financial.lastAssigned <= stream.issued && financial.executedThrough in 0..stream.matchingAppliedThrough)
        if (configuration.inputContractVersion == 1) require(financial.lastAssigned == stream.issued)
        require(financial.pendingAdmissionSequences.size.toLong() == financial.lastAssigned - financial.executedThrough)
        val financialOrders =
            liveOrders
                .filter {
                    it.order.marketId == stream.stream.marketId && it.phase == LiveOrderPhase.PENDING
                }.sortedBy { it.marketAdmissionSequence }
        require(financialOrders.map { it.admissionSequence } == financial.pendingAdmissionSequences)
        require(
            financialOrders.withIndex().all { (index, live) ->
                live.marketAdmissionSequence ==
                    Math.addExact(financial.executedThrough, index.toLong() + 1)
            },
        )
    }
}

internal fun newDispatchProgress(
    configuration: FundsDispatchConfiguration,
    ringCapacity: Int,
) = configuration.manifest.markets
    .associate { it.market.marketId to DispatchProgress(ringCapacity) }
    .toMutableMap()

internal fun FundsDispatchConfiguration.requireInitial(live: TradingLiveOrderSnapshot) {
    val order = live.order
    val reservation = live.reservation
    val context = context(order.marketId)
    require(live.phase == LiveOrderPhase.PENDING && live.admissionSequence > 0 && live.marketAdmissionSequence > 0)
    require(TradingIdentifiers.matchesOrder(order.orderId, manifest.lineage, live.admissionSequence))
    require(live.hasActiveReservation(context))
    require(reservation.assetId == context.market.reservationAsset(order.side))
    require(reservation.remainingQuantity == reservation.initialQuantity && reservation.remainingAmount == reservation.reservedAmount)
    require(
        reservation.remainingFeeReserveAmount == reservation.initialFeeReserveAmount && reservation.feeRemainder == FeeRemainder.ZERO,
    )
    require(reservation.releasedAmount == null)
}
