package com.exchange.core.trading.runtime

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.market.MarketDefinition
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.matching.result.MatchingResultState
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.BoundedTradingProgress
import com.exchange.core.trading.history.TradingBoundedRetention
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryRetention
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.execution.ExecutionReply
import com.exchange.core.trading.request.execution.InitializationReceipt
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.AckReceipt
import com.exchange.core.trading.request.inbox.EpochReceipt
import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.time.Instant

/**
 * 한 실행자가 접수·매칭·정산을 순서대로 처리하는 공통 소유자.
 * 계산을 모두 검사한 뒤 실제 상태를 쓰며, 쓰기 중 오류는 원상복구 대신 모든 정상 입구를 차단한다.
 * 복구 값의 검증·반영을 제공하며, Aeron 실행·저장 매체·로그 재생은 바깥 실행자가 소유한다.
 */
class TradingState(
    private val admissionCalculator: OrderAdmissionCalculator,
    private val settlementCalculator: OrderSettlementCalculator,
    historyStore: TradingHistoryStore? = null,
    historyBatchLimit: Int = 1_024,
    val boundedMode: Boolean = false,
) {
    private lateinit var admission: OrderAdmissionState

    init {
        require(!boundedMode || historyStore == null) { "bounded mode cannot own a historical index" }
        if (!boundedMode) {
            admission = OrderAdmissionState(emptyList(), admissionCalculator, historyStore, historyBatchLimit, ::evictHistory)
        }
    }

    private var engine = MatchingEngine()
    private var resultState = MatchingResultState()
    private val completions: MutableMap<Long, TradingCompletion> = linkedMapOf()
    private var funding: BoundedFundingState? = if (boundedMode) BoundedFundingState(admissionCalculator) else null
    val lifecycle: TradingLifecycle
        get() = if (!boundedMode) TradingLifecycle.RUNNING else funding?.lifecycle ?: TradingLifecycle.UNINITIALIZED

    private val execution = TradingExecution()
    private val admissionExecution = AdmissionExecution(execution, settlementCalculator)
    private val boundedExecution = BoundedExecution(execution, settlementCalculator)
    private val checkpointValidation = TradingCheckpointValidation(settlementCalculator)
    val isBlocked: Boolean get() = execution.isBlocked

    fun prepareDevelopmentBalance(
        opening: OpeningBalance,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): OpeningBalanceResult =
        if (boundedMode) {
            fundingCall { it.prepareDevelopmentBalance(opening, occurredAt) }
        } else {
            admissionCall {
                admission.prepareDevelopmentBalance(opening, ledgerTransactionId, occurredAt)
            }
        }

    fun admit(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision = admissionCall { admission.admit(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt) }

    fun admitWithContextCheck(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
        checkContext: (knownRequest: Boolean) -> Boolean,
    ): AdmissionDecision? =
        admissionCall {
            admission.admitWithContextCheck(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, checkContext)
        }

    fun admit(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision = admissionCall { admission.admit(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt) }

    fun hasRequest(
        userId: UserId,
        requestId: String,
    ): Boolean = admissionCall { admission.hasRequest(userId, requestId) }

    fun pendingOrders(marketId: MarketId): List<AdmissionRecord> = admissionCall { admission.pendingOrders(marketId) }

    /** 완료를 먼저 재사용하므로 후속 이벤트가 순번을 전진시켜도 다시 계산하지 않는다. */
    @JvmOverloads
    fun executePending(
        admissionSequence: Long,
        occurredAt: Instant,
        observer: TradingExecutionObserver = TradingExecutionObserver.NONE,
    ): TradingCompletion {
        checkUsable()
        completions[admissionSequence]?.let { return it }
        admissionCall { admission.completion(admissionSequence) }?.let { return it }
        admissionCall { admission.prepareHistoryCapacity() }
        require(admissionSequence > 0) { "승인 순번은 양수여야 합니다" }
        val record = requireNotNull(admissionCall { admission.accepted(admissionSequence) }) { "승인된 주문이 없습니다" }
        val first = admission.firstPending(record.candidate.order.marketId)
        if (first != null) require(first.sequence == admissionSequence) { "같은 마켓의 앞선 대기 주문부터 처리해야 합니다" }
        return admissionExecution.execute(record, first, occurredAt, observer, admission, engine, resultState, completions)
    }

    /** 정상 조회만 복사한다. 주문 실행 중에는 전체 상태 snapshot을 만들지 않는다. */
    fun snapshot(): TradingSnapshot =
        admissionCall {
            val current = admission.snapshot()
            val coldHistory = admission.completionHistory()
            val history = if (coldHistory == null) immutableList(completions.values) else immutableList(coldHistory)
            TradingSnapshot(
                current.balances,
                admission.reservations(),
                current.pendingOrders,
                history,
                admission.transactions(),
                if (coldHistory == null) resultState.snapshot().results else immutableList(history.map { it.matchingResult }),
                current.lastSequence,
                current.requests,
                current.preparations,
            )
        }

    /** 이력의 영속 저장을 기다린 뒤 저장이 확인된 과거 객체를 해제한다. */
    fun flushHistory() = admissionCall { admission.flushHistory() }

    fun historyRetention(): TradingHistoryRetention =
        admissionCall { admission.historyRetention().copy(retainedCompletions = completions.size) }

    /** 한도가 있는 대기 공간의 연속 구간을 flush한 뒤 현재 잔고·주문·활성 최초 결과만 복사한다. */
    fun checkpoint(): TradingCheckpoint =
        admissionCall {
            admission.flushHistory()
            admission.checkpoint(engine.activeCheckpoint(), completions.values.sortedBy { it.admission.sequence })
        }

    /**
     * 외부 TradingSnapshot reader가 먼저 이 빈 소유자의 저장소에 정확한 과거 이력을 복원한다.
     * 검증이 실패하면 소유자를 차단하며, 일부만 복원한 상태를 정상 조회에 공개하지 않는다.
     */
    fun restoreCheckpoint(checkpoint: TradingCheckpoint) =
        admissionCall {
            try {
                admission.validateCheckpointForRestore(checkpoint)
                check(completions.isEmpty() && resultState.snapshot().results.isEmpty()) { "trading checkpoint requires an empty owner" }
                val restoredCompletions = checkpointValidation.validateCheckpoint(admission, checkpoint)
                val restoredEngine = MatchingEngine().also { it.restoreActiveCheckpoint(checkpoint.matching) }
                val restoredResults =
                    MatchingResultState().also {
                        it.restoreActiveCheckpoint(
                            checkpoint.matching.markets.associate { market -> market.marketId to market.lastEngineSequence },
                            restoredCompletions.values.map { completion -> completion.matchingResult },
                        )
                    }
                execution.boundedMutation {
                    admission.applyCheckpoint(checkpoint)
                    engine = restoredEngine
                    resultState = restoredResults
                    completions.putAll(restoredCompletions)
                }
            } catch (failure: Throwable) {
                execution.block()
                admission.block()
                throw failure
            }
        }

    private fun evictHistory(batch: TradingHistoryBatch) {
        for (reservation in batch.reservations) {
            if (reservation.status != OrderReservationStatus.ACTIVE) {
                val record = admission.retainedAdmission(reservation.marketId, reservation.orderId)
                if (record != null) {
                    completions.remove(record.sequence)?.let { completion ->
                        resultState.releaseHistory(reservation.marketId, completion.executionId, reservation.orderId)
                    }
                    engine.releaseTerminalOrderIdentity(reservation.marketId, reservation.orderId)
                }
            }
        }
    }

    fun book(marketId: MarketId): List<RestingOrderSnapshot> {
        checkUsable()
        return engine.restingOrders(marketId)
    }

    fun lastEngineSequence(marketId: MarketId): Long {
        checkUsable()
        return engine.lastEngineSequence(marketId)
    }

    /** 명시적으로 선택한 최초 상태다. 이 모드의 소유자는 기존 이력 저장소를 생성하지 않는다. */
    fun initialize(manifest: TradingClusterManifest): InitializationReceipt = fundingCall { it.initialize(manifest) }

    fun rotateEpoch(
        userId: UserId,
        channel: Int,
        expectedEpoch: Long,
    ): EpochReceipt = fundingCall { it.rotateEpoch(userId, channel, expectedEpoch) }

    fun acknowledgeReceipts(
        userId: UserId,
        channel: Int,
        epoch: Long,
        through: Long,
    ): AckReceipt = fundingCall { it.acknowledgeReceipts(userId, channel, epoch, through) }

    fun admit(
        token: RequestToken,
        intent: OrderIntent,
        at: Instant,
    ): AdmissionReply = fundingCall { it.admit(token, intent, at) }

    @JvmOverloads
    fun executePending(
        command: ExecuteAdmission,
        at: Instant,
        observer: TradingExecutionObserver = TradingExecutionObserver.NONE,
    ): ExecutionReply {
        checkUsable()
        val owner = checkNotNull(funding)
        val input = owner.executionInput(command) ?: return ExecutionReply.AlreadyPassed
        return boundedExecution.execute(command, at, observer, owner, input, engine)
    }

    fun quarantine(
        position: Long,
        reason: String,
    ) = fundingCall { it.quarantine(position, reason) }

    fun boundedRetention(): TradingBoundedRetention = fundingCall { it.boundedRetention() }

    fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance = fundingCall { it.currentBalance(userId, assetId) }

    fun recoveryState(): TradingRecoveryState =
        fundingCall { owner ->
            val current = owner.recoveryState()
            TradingRecoveryState(
                current.manifest,
                current.lifecycle,
                current.balances,
                current.feeRevenueByAsset,
                current.usedBalances,
                current.preparations,
                current.accounts,
                current.liveOrders,
                current.markets,
                engine.activeCheckpoint(),
                current.inbox,
                current.lastAdmissionSequence,
                current.lastPreparationSequence,
                current.preparationCanonicalBytes,
                current.incident,
                current.policySnapshot,
            )
        }

    val isBounded: Boolean get() = boundedMode

    fun progress(): BoundedTradingProgress = fundingCall { it.progress() }

    /** 금융·엔진 후보와 관계를 모두 검사한 뒤 두 소유자를 함께 게시한다. */
    fun restoreRecoveryState(saved: TradingRecoveryState) {
        check(boundedMode && !isBlocked && funding?.lifecycle == TradingLifecycle.UNINITIALIZED) {
            "bounded restore requires an empty owner"
        }
        try {
            val candidate = BoundedFundingState(admissionCalculator)
            candidate.restoreRecoveryState(
                BoundedFundingRecoveryState(
                    saved.manifest,
                    saved.lifecycle,
                    saved.balances,
                    saved.feeRevenueByAsset,
                    saved.usedBalances,
                    saved.preparations,
                    saved.accounts,
                    saved.liveOrders,
                    saved.markets,
                    saved.inbox,
                    saved.lastAdmissionSequence,
                    saved.lastPreparationSequence,
                    saved.preparationCanonicalBytes,
                    saved.incident,
                    saved.policySnapshot,
                ),
                settlementCalculator,
            )
            val restoredEngine = MatchingEngine().also { it.restoreActiveCheckpoint(saved.matching) }
            checkpointValidation.validateRecoveryRelationship(candidate.recoveryState(), saved.matching)
            execution.boundedMutation {
                engine = restoredEngine
                funding = candidate
            }
        } catch (failure: Throwable) {
            execution.block()
            throw failure
        }
    }

    private inline fun <T> fundingCall(action: (BoundedFundingState) -> T): T {
        check(boundedMode && !isBlocked) { "bounded trading owner is not usable" }
        val owner = checkNotNull(funding)
        try {
            return action(owner)
        } finally {
            if (owner.isBlocked) execution.block()
        }
    }

    private inline fun <T> admissionCall(action: () -> T): T {
        check(!boundedMode) { "legacy history API is unavailable in bounded mode" }
        checkUsable()
        try {
            return action()
        } finally {
            if (admission.isBlocked) execution.block()
        }
    }

    private fun checkUsable() {
        check(!isBlocked) { "공통 거래 상태가 차단됐습니다" }
        if (boundedMode) check(funding?.lifecycle == TradingLifecycle.RUNNING) { "bounded trading is not ready or quarantined" }
    }

    private fun <T> immutableList(values: Collection<T>): List<T> = java.util.List.copyOf(values)
}
