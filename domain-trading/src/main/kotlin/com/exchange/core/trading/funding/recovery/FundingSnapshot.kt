package com.exchange.core.trading.funding.recovery

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.history.BoundedMarketExecutionProgress
import com.exchange.core.trading.history.BoundedTradingProgress
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.tradingTextBytes
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import java.math.BigInteger

internal fun FundingSession.recoveryState(): BoundedFundingRecoveryState {
    check(!isBlocked) { "cannot snapshot a failed or legacy owner" }
    val current = checkNotNull(bounded) { "trading is not initialized" }
    return BoundedFundingRecoveryState(
        current.manifest,
        current.lifecycle,
        current.balances.values.sortedWith(compareBy({ it.userId.value }, { it.assetId.value })),
        current.feeRevenue.toSortedMap(compareBy { it.value }),
        current.balances.keys.sortedWith(compareBy({ it.userId.value }, { it.assetId.value })),
        current.preparations.values.toList(),
        current.accounts.sortedBy { it.value },
        current.liveBySequence.values
            .sortedBy { it.admissionSequence }
            .map { it.snapshot() },
        current.markets.entries.sortedBy { it.key.value }.map { (market, progress) ->
            TradingMarketProgressSnapshot(
                market,
                progress.lastAssigned,
                progress.executedThrough,
                progress.pending.map { it.admissionSequence },
            )
        },
        current.inbox.snapshot(),
        current.lastAdmissionSequence,
        current.lastPreparationSequence,
        current.preparationBytes,
        current.incident,
    )
}

/** 크기가 제한된 설정 시장 벡터만 복사하므로 주문·이력 수가 늘어도 작업량은 일정하다. */
internal fun FundingSession.progress(): BoundedTradingProgress {
    check(!isBlocked)
    val current = bounded ?: return BoundedTradingProgress(TradingLifecycle.UNINITIALIZED, 0L, emptyList())
    return BoundedTradingProgress(
        current.lifecycle,
        current.lastAdmissionSequence,
        current.markets.entries.map { (market, state) ->
            BoundedMarketExecutionProgress(
                marketId = market,
                lastAssigned = state.lastAssigned,
                executedThrough = state.executedThrough,
                dispatchIssued = dispatch?.issued(market),
                settledResultThrough = results?.through(market),
                settledDispatchThrough = results?.dispatchedThrough(market),
            )
        },
    )
}

internal fun FundingSession.restoreRecoveryState(
    saved: BoundedFundingRecoveryState,
    settlementCalculator: OrderSettlementCalculator,
    restoreActiveDispatchBytes: Boolean = false,
    allowImmediateLimit: Boolean = false,
) {
    requireExpectedManifest(saved.manifest)
    check(!isBlocked && bounded == null) { "bounded restore requires an empty owner" }
    boundedMutation {
        val manifest = saved.manifest
        val limits = manifest.limits
        validateBoundedManifest(manifest)
        val candidate = BoundedTradingData(manifest)
        require(candidate.assets.size <= limits.maxAssets)
        validateLifecycle(saved)
        candidate.restoreBalances(saved, admissionCalculator)
        val supplied = restoreOpeningBalances(candidate, saved)
        restoreLiveOrders(candidate, saved, settlementCalculator, restoreActiveDispatchBytes, allowImmediateLimit)
        val pendingSequences = candidate.restoreMarketProgress(saved)
        candidate.validateHoldsAndTotals(supplied, pendingSequences)
        restoreInbox(candidate, saved, allowImmediateLimit)
        candidate.lastAdmissionSequence = saved.lastAdmissionSequence
        candidate.lastPreparationSequence = saved.lastPreparationSequence
        candidate.lifecycle = saved.lifecycle
        candidate.incident = saved.incident
        installRestoredState(candidate)
    }
}

private fun validateLifecycle(saved: BoundedFundingRecoveryState) {
    require(saved.lifecycle != TradingLifecycle.UNINITIALIZED)
    require((saved.lifecycle == TradingLifecycle.QUARANTINED) == (saved.incident != null))
    saved.incident?.let { require(it.position >= 0 && it.reason.isNotBlank() && it.reason.length <= 128) }
    require(saved.lastAdmissionSequence >= 0 && saved.lastPreparationSequence >= 0 && saved.preparationCanonicalBytes >= 0)
}

private fun BoundedTradingData.restoreBalances(
    saved: BoundedFundingRecoveryState,
    admissionCalculator: OrderAdmissionCalculator,
) {
    val candidate = this
    val limits = manifest.limits
    require(saved.accounts.size <= limits.maxAccounts && saved.accounts.size == saved.accounts.distinct().size)
    for (account in saved.accounts) {
        require(admissionCalculator.validIdentifier(account.value, accountPart = true))
        require(tradingTextBytes(account.value) <= limits.maxIdentifierBytes)
        candidate.accounts.add(account)
    }
    require(saved.balances.size <= limits.maxBalanceKeys)
    for (balance in saved.balances) {
        require(balance.userId in candidate.accounts && balance.assetId in candidate.assets)
        require(
            candidate.balances.put(TradingBalanceKey(balance.userId, balance.assetId), balance) == null,
        ) { "duplicate recovery balance" }
    }
    require(saved.usedBalances.size == saved.usedBalances.distinct().size && saved.usedBalances.toSet() == candidate.balances.keys)
}

private fun FundingSession.restoreOpeningBalances(
    candidate: BoundedTradingData,
    saved: BoundedFundingRecoveryState,
): Map<AssetId, BigInteger> {
    val manifest = saved.manifest
    val limits = manifest.limits
    require(saved.preparations.size <= limits.maxPreparations && saved.lastPreparationSequence == saved.preparations.size.toLong())
    val supplied = linkedMapOf<AssetId, BigInteger>()
    val preparedKeys = hashSetOf<TradingBalanceKey>()
    for ((index, preparation) in saved.preparations.withIndex()) {
        val opening = preparation.opening
        val key = TradingBalanceKey(opening.userId, opening.assetId)
        require(key in candidate.balances && preparedKeys.add(key)) { "duplicate or unknown prepared balance" }
        require(!preparation.alreadyPrepared)
        require(preparation.ledgerTransactionId == TradingIdentifiers.opening(manifest.lineage, index.toLong() + 1))
        require(candidate.preparations.put(opening.preparationId, preparation) == null) { "duplicate preparation identity" }
        val bytes = preparationBytes(opening)
        require(tradingTextBytes(opening.preparationId) <= limits.maxIdentifierBytes)
        candidate.preparationBytes = Math.addExact(candidate.preparationBytes, bytes)
        supplied[opening.assetId] =
            (supplied[opening.assetId] ?: BigInteger.ZERO).add(BigInteger.valueOf(opening.amount.value))
    }
    require(
        candidate.preparationBytes == saved.preparationCanonicalBytes && candidate.preparationBytes <= limits.maxPreparationBytes,
    )
    for ((asset, fee) in saved.feeRevenueByAsset) {
        require(asset in candidate.assets && fee.signum() >= 0 && fee.bitLength() <= candidate.feeRevenueBitLimit)
        if (fee.signum() != 0) candidate.feeRevenue[asset] = fee
    }
    return supplied
}

private fun FundingSession.restoreLiveOrders(
    candidate: BoundedTradingData,
    saved: BoundedFundingRecoveryState,
    settlementCalculator: OrderSettlementCalculator,
    restoreActiveDispatchBytes: Boolean,
    allowImmediateLimit: Boolean,
) {
    val manifest = saved.manifest
    val limits = manifest.limits
    require(saved.liveOrders.size <= limits.maxActiveOrders)
    val marketOrderSequences = hashSetOf<Pair<MarketId, Long>>()
    for (order in saved.liveOrders) {
        require(order.admissionSequence in 1..saved.lastAdmissionSequence && order.marketAdmissionSequence > 0)
        require(order.order.orderId == TradingIdentifiers.order(manifest.lineage, order.admissionSequence))
        require(order.order.userId in candidate.accounts)
        require(
            marketOrderSequences.add(order.order.marketId to order.marketAdmissionSequence),
        ) { "duplicate live market sequence" }
        val context = requireNotNull(candidate.contexts[order.order.marketId])
        require(admissionCalculator.validOrderIdentifiers(order.order))
        val timeInForce = order.order.timeInForce
        val allowedImmediateLimit = if (allowImmediateLimit) timeInForce else null
        require(admissionCalculator.supports(order.order.orderType, timeInForce, allowedImmediateLimit))
        require(order.phase == LiveOrderPhase.PENDING || order.order.canRest()) { "only GTC or GTD limits can rest" }
        require(order.hasActiveReservation(context)) { "live order and reservation differ" }
        val activeDispatchBytes =
            if (restoreActiveDispatchBytes) FundsDispatchCharge.active(order.order, context) else 0L
        val live =
            BoundedLiveOrder(
                order.admissionSequence,
                order.marketAdmissionSequence,
                order.order,
                order.reservation,
                order.phase,
                activeDispatchBytes,
            )
        settlementCalculator.validateReservation(context.market, live.reservation)
        require(candidate.liveBySequence.put(order.admissionSequence, live) == null)
        require(candidate.liveByOrder.put(order.order.marketId to order.order.orderId, live) == null)
        require(TradingBalanceKey(order.order.userId, context.market.baseAssetId) in candidate.balances)
        require(TradingBalanceKey(order.order.userId, context.market.quoteAssetId) in candidate.balances)
        candidate.markets.getValue(order.order.marketId).activeCount++
    }
}

private fun BoundedTradingData.restoreMarketProgress(saved: BoundedFundingRecoveryState): Set<Long> {
    val limits = manifest.limits
    require(
        saved.markets.size == this.markets.size && saved.markets
            .map { it.marketId }
            .distinct()
            .size == saved.markets.size,
    )
    var assignedTotal = 0L
    val pendingSequences = hashSetOf<Long>()
    for (market in saved.markets) {
        val progress = requireNotNull(this.markets[market.marketId])
        require(market.executedThrough >= 0 && market.lastAssigned >= market.executedThrough)
        require(progress.activeCount <= limits.maxMarketActiveOrders)
        require(market.pendingAdmissionSequences.size <= limits.maxMarketPendingOrders)
        require(market.lastAssigned - market.executedThrough == market.pendingAdmissionSequences.size.toLong())
        progress.lastAssigned = market.lastAssigned
        progress.executedThrough = market.executedThrough
        assignedTotal = Math.addExact(assignedTotal, market.lastAssigned)
        for ((index, sequence) in market.pendingAdmissionSequences.withIndex()) {
            val order = requireNotNull(this.liveBySequence[sequence])
            require(
                order.order.marketId == market.marketId && order.phase == LiveOrderPhase.PENDING && pendingSequences.add(sequence),
            )
            require(order.marketAdmissionSequence == Math.addExact(market.executedThrough, index.toLong() + 1L))
            require(
                order.reservation.remainingQuantity == order.order.quantity &&
                    order.reservation.remainingAmount == order.reservation.reservedAmount,
            )
            require(
                order.reservation.remainingFeeReserveAmount == order.reservation.initialFeeReserveAmount &&
                    order.reservation.feeRemainder == FeeRemainder.ZERO,
            )
            progress.pending.addLast(order)
        }
        this.pendingCount = Math.addExact(this.pendingCount, progress.pending.size)
    }
    require(assignedTotal == saved.lastAdmissionSequence && this.pendingCount <= limits.maxPendingOrders)
    return pendingSequences
}

private fun BoundedTradingData.validateHoldsAndTotals(
    supplied: Map<AssetId, BigInteger>,
    pendingSequences: Set<Long>,
) {
    val holds = linkedMapOf<TradingBalanceKey, Long>()
    for (order in this.liveBySequence.values) {
        val progress = this.markets.getValue(order.order.marketId)
        require(order.marketAdmissionSequence <= progress.lastAssigned)
        require((order.phase == LiveOrderPhase.PENDING) == (order.admissionSequence in pendingSequences))
        if (order.phase == LiveOrderPhase.RESTING) require(order.marketAdmissionSequence <= progress.executedThrough)
        val key = TradingBalanceKey(order.reservation.userId, order.reservation.assetId)
        holds[key] = Math.addExact(holds[key] ?: 0L, order.reservation.remainingAmount.value)
    }
    val totals = linkedMapOf<AssetId, BigInteger>()
    for ((key, balance) in this.balances) {
        require(balance.hold.value == (holds.remove(key) ?: 0L)) { "hold differs from active reservations" }
        val amount =
            BigInteger
                .valueOf(balance.available.value)
                .add(BigInteger.valueOf(balance.hold.value))
        totals[balance.assetId] = (totals[balance.assetId] ?: BigInteger.ZERO).add(amount)
    }
    require(holds.isEmpty())
    for (asset in this.assets) {
        require(
            (totals[asset] ?: BigInteger.ZERO).add(this.feeRevenue[asset] ?: BigInteger.ZERO) ==
                (supplied[asset] ?: BigInteger.ZERO),
        ) {
            "recovery asset conservation differs from opening funding"
        }
    }
}

private fun FundingSession.restoreInbox(
    candidate: BoundedTradingData,
    saved: BoundedFundingRecoveryState,
    allowImmediateLimit: Boolean,
) {
    val manifest = saved.manifest
    candidate.inbox.restore(saved.inbox)
    val acceptedSequences = hashSetOf<Long>()
    val acceptedMarketSequences = hashSetOf<Pair<MarketId, Long>>()
    for (channel in saved.inbox.channels) {
        require(channel.userId in candidate.accounts)
        for (entry in channel.entries) {
            val context = requireNotNull(candidate.contexts[entry.intent.marketId])
            require(manifest.supportsCommandVersion(entry.intent.marketId, entry.intent.expectedConfigurationVersion))
            val receipt = entry.receipt
            if (receipt.code == AdmissionCode.ACCEPTED) {
                val sequence = requireNotNull(receipt.admissionSequence)
                require(acceptedSequences.add(sequence)) { "multiple request tokens claim one admission" }
                require(
                    sequence <= saved.lastAdmissionSequence &&
                        receipt.orderId == TradingIdentifiers.order(manifest.lineage, sequence),
                )
                require(
                    requireNotNull(receipt.marketAdmissionSequence) <=
                        candidate.markets.getValue(context.market.marketId).lastAssigned,
                )
                require(acceptedMarketSequences.add(context.market.marketId to receipt.marketAdmissionSequence)) {
                    "multiple request tokens claim one market admission"
                }
                val original = entry.intent.toAdmission(requireNotNull(receipt.orderId), channel.userId)
                admissionCalculator.validateAcceptedOrder(
                    original,
                    context.market,
                    context.feePolicySnapshot,
                    allowedImmediateLimit = if (allowImmediateLimit) entry.intent.timeInForce else null,
                )
                candidate.liveBySequence[sequence]?.let { live ->
                    require(live.order == original && live.marketAdmissionSequence == receipt.marketAdmissionSequence)
                }
            }
        }
    }
}
