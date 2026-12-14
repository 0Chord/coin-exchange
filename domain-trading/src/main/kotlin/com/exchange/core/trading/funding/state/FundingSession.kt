package com.exchange.core.trading.funding.state

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.dispatch.FundsDispatchData
import com.exchange.core.trading.funding.ledger.FundsLedger
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.history.TradingBoundedRetention
import com.exchange.core.trading.history.query.QueryFactRetention
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.execution.InitializationReceipt
import com.exchange.core.trading.request.execution.TradingIncident
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.execution.TradingWriteGuard
import com.exchange.core.trading.request.inbox.AckReceipt
import com.exchange.core.trading.request.inbox.EpochReceipt
import com.exchange.core.trading.request.inbox.EpochStatus
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.tradingTextBytes

/** 한 실행기가 소유한 자금 상태다. 일부만 반영된 뒤 예외가 나면 다음 변경을 차단한다. */
internal class FundingSession(
    val admissionCalculator: OrderAdmissionCalculator,
    val expectedManifest: TradingClusterManifest? = null,
    val dispatchConfiguration: FundsDispatchConfiguration? = null,
    val resultLimits: FundsResultLimits = FundsResultLimits(),
    val persistRecoveryLedger: Boolean = false,
    val archiveFacts: FundsArchiveFacts? = null,
    val directDispatchReads: Boolean = false,
) {
    var bounded: BoundedTradingData? = null
        private set
    var dispatch: FundsDispatchData? = dispatchConfiguration?.let { FundsDispatchData(it, directDispatchReads) }
        private set
    var results: FundsResultData? = dispatchConfiguration?.let { FundsResultData(it, resultLimits) }
        private set
    var queryAdmissions: QueryFactRetention<FundsOrderDispatch>? = newQueryAdmissions()
        private set
    var querySettlements: QueryFactRetention<SettlementFact>? = newQuerySettlements()
        private set
    var ledger: FundsLedger? =
        if (persistRecoveryLedger) FundsLedger(requireNotNull(expectedManifest).lineage) else null
        private set
    private val totals = linkedMapOf<AssetId, Long>()
    private val approvals = linkedMapOf<Long, FundsOrderDispatch>()
    private val writes = TradingWriteGuard()
    val cancellations = PendingCancellations(writes)
    val assetTotals: Map<AssetId, Long> get() = totals
    val approvalInputs: Map<Long, FundsOrderDispatch> get() = approvals

    init {
        require(dispatchConfiguration == null || expectedManifest == dispatchConfiguration.manifest) {
            "funds dispatch requires the assembled financial manifest"
        }
        if (archiveFacts != null) {
            val configuration = requireNotNull(dispatchConfiguration)
            require(!persistRecoveryLedger && configuration.inputContractVersion == 2 && configuration.queryRetention == null)
        }
        if (persistRecoveryLedger) {
            val configuration = requireNotNull(dispatchConfiguration)
            require(configuration.queryRetention?.capabilityVersion == 2)
            val availableSnapshotBytes = FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES - FundsLedgerRecovery.SNAPSHOT_BYTES
            require(resultLimits.snapshotByteUpperBound(configuration) <= availableSnapshotBytes) {
                "자금 원장 보존 공간이 스냅샷 한도를 초과합니다"
            }
        }
    }

    val lifecycle: TradingLifecycle get() = bounded?.lifecycle ?: TradingLifecycle.UNINITIALIZED
    val isBlocked: Boolean get() = writes.isBlocked

    fun installRestoredState(
        financial: BoundedTradingData,
        dispatch: FundsDispatchData? = this.dispatch,
        results: FundsResultData? = this.results,
        queryAdmissions: QueryFactRetention<FundsOrderDispatch>? = this.queryAdmissions,
        querySettlements: QueryFactRetention<SettlementFact>? = this.querySettlements,
        ledger: FundsLedger? = this.ledger,
    ) {
        writes.checkActive()
        check(bounded == null) { "funds restore requires an empty owner" }
        this.dispatch = dispatch
        this.results = results
        this.queryAdmissions = queryAdmissions
        this.querySettlements = querySettlements
        this.ledger = ledger
        bounded = financial
    }

    fun restorePendingOrders(
        assetTotals: Map<AssetId, Long>,
        approvalInputs: List<FundsOrderDispatch>,
        cancellations: List<FundsCancellationSnapshot>,
        lastCancellationSequence: Long,
    ) {
        writes.checkActive()
        check(bounded == null) { "funds restore requires an empty owner" }
        totals.putAll(assetTotals)
        approvalInputs.forEach { approvals[it.admissionSequence] = it }
        this.cancellations.restore(cancellations, lastCancellationSequence)
    }

    fun recordAssetTotal(
        assetId: AssetId,
        total: Long,
    ) {
        writes.checkActive()
        totals[assetId] = total
    }

    fun recordApproval(input: FundsOrderDispatch) {
        writes.checkActive()
        approvals[input.admissionSequence] = input
    }

    fun finishApproval(sequence: Long) {
        writes.checkActive()
        approvals.remove(sequence)
    }

    fun initialize(manifest: TradingClusterManifest): InitializationReceipt {
        check(!isBlocked) { "bounded initialization requires a usable bounded owner" }
        requireExpectedManifest(manifest)
        bounded?.let {
            require(it.manifest == manifest) { "cluster manifest cannot change" }
            return InitializationReceipt.ALREADY_INITIALIZED
        }
        validateBoundedManifest(manifest)
        bounded = BoundedTradingData(manifest)
        return InitializationReceipt.INITIALIZED
    }

    fun validateBoundedManifest(manifest: TradingClusterManifest) {
        require(manifest.markets.size <= manifest.limits.maxMarkets)
        val assets = manifest.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
        require(assets.size <= manifest.limits.maxAssets)
        for (context in manifest.markets) {
            require(context.feePolicySnapshot.productType == FeeProductType.SPOT)
            require(admissionCalculator.validIdentifier(context.market.marketId.value))
            require(admissionCalculator.validIdentifier(context.market.baseAssetId.value, accountPart = true))
            require(admissionCalculator.validIdentifier(context.market.quoteAssetId.value, accountPart = true))
            require(tradingTextBytes(context.market.marketId.value) <= manifest.limits.maxIdentifierBytes)
            require(tradingTextBytes(context.market.baseAssetId.value) <= manifest.limits.maxIdentifierBytes)
            require(tradingTextBytes(context.market.quoteAssetId.value) <= manifest.limits.maxIdentifierBytes)
        }
    }

    fun rotateEpoch(
        userId: UserId,
        channel: Int,
        expectedEpoch: Long,
    ): EpochReceipt {
        val current = runningBounded()
        if (!admissionCalculator.validIdentifier(userId.value, accountPart = true) ||
            tradingTextBytes(userId.value) > current.manifest.limits.maxIdentifierBytes
        ) {
            return EpochReceipt(EpochStatus.INVALID_CHANNEL, 0)
        }
        if (userId !in current.accounts && current.accounts.size >= current.manifest.limits.maxAccounts) {
            return EpochReceipt(EpochStatus.RETRYABLE_CAPACITY, 0)
        }
        return boundedMutation {
            val result = current.inbox.rotateEpoch(userId, channel, expectedEpoch)
            if (result.status == EpochStatus.ISSUED || result.status == EpochStatus.ALREADY_ISSUED ||
                result.status == EpochStatus.SUPERSEDED
            ) {
                current.accounts.add(userId)
            }
            result
        }
    }

    fun acknowledgeReceipts(
        userId: UserId,
        channel: Int,
        epoch: Long,
        through: Long,
    ): AckReceipt {
        val current = runningBounded()
        return boundedMutation { current.inbox.acknowledge(userId, channel, epoch, through) }
    }

    fun newQueryAdmissions(): QueryFactRetention<FundsOrderDispatch>? =
        dispatchConfiguration?.queryRetention?.let {
            QueryFactRetention(
                it,
                false,
                { fact -> fact.order.marketId },
                { fact -> fact.admissionSequence },
                { fact -> fact.dispatchCanonicalBytes },
            )
        }

    fun newQuerySettlements(): QueryFactRetention<SettlementFact>? =
        dispatchConfiguration?.settlementRetention?.let {
            QueryFactRetention(it, true, { fact -> fact.stream.marketId }, SettlementFact::resultSequence, SettlementFact::canonicalBytes)
        }

    internal fun block() = writes.block()

    fun requireExpectedManifest(manifest: TradingClusterManifest) {
        require(expectedManifest == null || expectedManifest == manifest) { "funding manifest differs from assembled configuration" }
    }

    fun quarantine(
        position: Long,
        reason: String,
    ) {
        check(!isBlocked)
        val current = checkNotNull(bounded) { "trading is not initialized" }
        require(position >= 0 && reason.isNotBlank() && reason.length <= 128)
        val incident = TradingIncident(position, reason)
        if (current.lifecycle == TradingLifecycle.QUARANTINED) {
            require(current.incident == incident) { "first quarantine incident cannot change" }
            return
        }
        boundedMutation {
            current.incident = incident
            current.lifecycle = TradingLifecycle.QUARANTINED
        }
    }

    fun boundedRetention(): TradingBoundedRetention {
        val current = runningBounded()
        return TradingBoundedRetention(
            current.balances.size,
            current.accounts.size,
            current.preparations.size,
            current.liveBySequence.size,
            current.pendingCount,
            current.inbox.entryCount,
            current.inbox.canonicalBytes,
        )
    }

    fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance {
        val current = runningBounded()
        return current.balances[TradingBalanceKey(userId, assetId)] ?: Balance(userId, assetId, Amount.ZERO, Amount.ZERO)
    }

    fun runningBounded(): BoundedTradingData {
        check(!isBlocked) { "bounded trading owner is not usable" }
        val current = checkNotNull(bounded) { "trading is not initialized" }
        check(current.lifecycle == TradingLifecycle.RUNNING) { "trading lineage is quarantined" }
        return current
    }

    inline fun <T> boundedMutation(crossinline action: () -> T): T = writes.mutate(action)
}
