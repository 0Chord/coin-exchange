package com.exchange.core.trading.funding

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.funding.recovery.FundingSnapshot
import com.exchange.core.trading.funding.recovery.FundsRecoveryAccounts
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.funding.recovery.FundsRoleRestore
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.history.BoundedTradingProgress
import com.exchange.core.trading.history.TradingBoundedRetention
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.history.query.QueryFactsAck
import com.exchange.core.trading.history.query.QueryFactsAckStatus
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.history.query.QueryFactsRead
import com.exchange.core.trading.history.query.QueryFactsReadStatus
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyState
import com.exchange.core.trading.protocol.dispatch.FundsDispatchAck
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.execution.InitializationReceipt
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.AckReceipt
import com.exchange.core.trading.request.inbox.EpochReceipt
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingRoleTopology
import java.math.BigInteger
import java.time.Instant

/** 매칭 엔진 없이 공통 잔고·예약·접수와 정산 효과를 배타적으로 쓰는 금융 소유자다. */
class BoundedFundingState(
    admissionCalculator: OrderAdmissionCalculator,
    expectedManifest: TradingClusterManifest? = null,
    dispatchConfiguration: FundsDispatchConfiguration? = null,
    resultLimits: FundsResultLimits = FundsResultLimits(),
    persistRecoveryLedger: Boolean = false,
    archiveFacts: FundsArchiveFacts? = null,
    directDispatchReads: Boolean = false,
) {
    private val session =
        FundingSession(
            admissionCalculator,
            expectedManifest,
            dispatchConfiguration,
            resultLimits,
            persistRecoveryLedger,
            archiveFacts,
            directDispatchReads,
        )

    private val admission = FundsAdmission(session)
    private val cancellation = FundsCancellation(session)
    private val openingBalance = FundsOpeningBalance(session)
    private val results = FundsResultApplication(session)
    private val execution = IntegratedFundsExecution(session)
    private val snapshot = FundingSnapshot(session)
    private val recovery = FundsRoleRestore(session)

    val lifecycle: TradingLifecycle get() = session.lifecycle
    val isBlocked: Boolean get() = session.isBlocked

    fun initialize(manifest: TradingClusterManifest): InitializationReceipt = session.initialize(manifest)

    fun sealedPolicyChange(frame: PolicyFrame? = null): TradingPolicyChange? = session.bounded?.policies?.sealedChange(frame)

    fun expandedPolicy(
        frame: PolicyFrame,
        atLogPosition: Long,
        successor: TradingRoleTopology,
    ): PolicySnapshot {
        val current = session.runningBounded()
        return requireNotNull(current.policies).expanded(frame, atLogPosition, current.lastAdmissionSequence, successor)
    }

    fun policy(
        frame: PolicyFrame,
        atLogPosition: Long,
        successor: TradingRoleTopology? = null,
    ): PolicyReply {
        val current = session.runningBounded()
        val configuration = session.dispatchConfiguration ?: return PolicyReply("UNSUPPORTED")
        if (configuration.inputContractVersion != 2) return PolicyReply("UNSUPPORTED")
        val ledgerBytes = if (session.ledger != null) FundsLedgerRecovery.SNAPSHOT_BYTES else 0L
        val bound = session.resultLimits.snapshotByteUpperBound(configuration) + ledgerBytes
        if (bound + PolicyCodec.MAX_SNAPSHOT_BYTES + 4L > FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES) {
            return PolicyReply("INSUFFICIENT_CAPACITY")
        }
        return session.boundedMutation {
            val policies = current.policies ?: TradingPolicyState(current.manifest, configuration.assignments)
            val reply =
                policies.apply(frame, atLogPosition, current.lastAdmissionSequence, successor) { market ->
                    current.markets.getValue(market).activeCount == 0 &&
                        session.dispatch?.issued(market) == session.results?.dispatchedThrough(market) &&
                        session.cancellations.snapshot().none { it.input.order.marketId == market }
                }
            current.policies = policies
            reply
        }
    }

    fun rotateEpoch(
        userId: UserId,
        channel: Int,
        expectedEpoch: Long,
    ): EpochReceipt = session.rotateEpoch(userId, channel, expectedEpoch)

    fun acknowledgeReceipts(
        userId: UserId,
        channel: Int,
        epoch: Long,
        through: Long,
    ): AckReceipt = session.acknowledgeReceipts(userId, channel, epoch, through)

    fun admit(
        token: RequestToken,
        intent: OrderIntent,
        at: Instant,
        atLogPosition: Long = 0L,
        allowLimitIoc: Boolean = false,
        allowLimitFok: Boolean = false,
    ): AdmissionReply = admission.admit(token, intent, at, atLogPosition, allowLimitIoc, allowLimitFok)

    /** 취소 의무만 기록한다. 매칭 종료 결과를 받기 전에는 예약을 반환하지 않는다. */
    fun admitCancel(
        token: RequestToken,
        intent: CancelIntent,
    ): CancelReply = cancellation.admit(token, intent)

    fun prepareDevelopmentBalance(
        opening: OpeningBalance,
        at: Instant,
        atLogPosition: Long = 0L,
    ): OpeningBalanceResult = openingBalance.prepare(opening, at, atLogPosition)

    fun ledgerProgress(): FundsLedgerProgress? {
        session.runningBounded()
        return session.ledger?.progress()
    }

    fun recoveryAccounts(
        offset: Int,
        maxRows: Int,
    ): FundsRecoveryAccounts? = snapshot.recoveryAccounts(offset, maxRows)

    fun readLedgerBatch(sequence: Long): FundsLedgerBatch? {
        session.runningBounded()
        return session.ledger?.read(sequence)
    }

    fun acknowledgeLedger(through: Long): Boolean {
        session.runningBounded()
        return session.boundedMutation { session.ledger?.acknowledge(through) == true }
    }

    /** 조회는 전달 자료를 소비하거나 예약을 해제하지 않는다. */
    val queryRetentionConfiguration: QueryRetentionConfiguration? get() = session.dispatchConfiguration?.queryRetention

    fun readQueryAdmissions(
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): QueryFactsRead<FundsOrderDispatch> {
        session.runningBounded()
        return session.queryAdmissions?.read(null, fromSequence, maxEntries, maxBytes) ?: QueryFactsRead(QueryFactsReadStatus.DISABLED)
    }

    fun queryAdmissionsProgress(): QueryFactsProgress? {
        session.runningBounded()
        return session.queryAdmissions?.progress()
    }

    fun acknowledgeQueryAdmissions(
        consumerId: String,
        through: Long,
    ): QueryFactsAck {
        session.runningBounded()
        val retained = session.queryAdmissions ?: return QueryFactsAck(QueryFactsAckStatus.DISABLED, 0)
        return session.boundedMutation { retained.acknowledge(consumerId, null, through) }
    }

    fun readQuerySettlements(
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): QueryFactsRead<SettlementFact> {
        session.runningBounded()
        if (session.results?.matches(stream) != true) return QueryFactsRead(QueryFactsReadStatus.INVALID_STREAM)
        return session.querySettlements?.read(stream.marketId, fromSequence, maxEntries, maxBytes)
            ?: QueryFactsRead(QueryFactsReadStatus.DISABLED)
    }

    fun querySettlementsProgress(stream: MatchingResultStream): QueryFactsProgress? {
        session.runningBounded()
        if (session.results?.matches(stream) != true) return null
        return session.querySettlements?.progress(stream.marketId)
    }

    fun acknowledgeQuerySettlements(
        consumerId: String,
        stream: MatchingResultStream,
        through: Long,
    ): QueryFactsAck {
        session.runningBounded()
        if (session.results?.matches(stream) != true) return QueryFactsAck(QueryFactsAckStatus.INVALID_STREAM, 0)
        val retained = session.querySettlements ?: return QueryFactsAck(QueryFactsAckStatus.DISABLED, 0)
        return session.boundedMutation { retained.acknowledge(consumerId, stream.marketId, through) }
    }

    fun pendingDispatch(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): FundsDispatchRead {
        session.runningBounded()
        return checkNotNull(session.dispatch) { "dispatch is only available to the funds role" }
            .read(stream, fromSequence, maxEntries, maxBytes)
    }

    /** 자금 소유자가 현재 로그 명령의 적용을 마친 다음 호출한다. */
    fun publishCommittedDispatch() {
        session.runningBounded()
        checkNotNull(session.dispatch).publishCommitted()
    }

    fun invalidateCommittedDispatch() {
        session.dispatch?.invalidateCommitted()
    }

    fun readCommittedDispatch(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): FundsDispatchRead? = session.dispatch?.readCommitted(stream, fromSequence, maxEntries, maxBytes)

    /** 서비스 소유자가 같은 바이트 한도에서 연속한 전체 페이지를 한 번에 읽는다. */
    fun pendingDispatchPages(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
        pageEntries: Int,
    ): FundsDispatchRead {
        session.runningBounded()
        require(pageEntries > 0 && maxEntries >= pageEntries && maxEntries % pageEntries == 0)
        return checkNotNull(session.dispatch) { "dispatch is only available to the funds role" }
            .read(stream, fromSequence, maxEntries, maxBytes, pageEntries)
    }

    /** 상대의 연속 업무 적용 확인은 전달 보존만 회수한다. 금융 실행 완료와 별개다. */
    fun acknowledgeMatchingApplied(ack: FundsMatchingAppliedAck): FundsDispatchAck {
        session.runningBounded()
        val currentDispatch = checkNotNull(session.dispatch) { "dispatch is only available to the funds role" }
        return session.boundedMutation { currentDispatch.acknowledge(ack) }
    }

    /** 자금에 확정한 결과까지의 누적 확인이다. 조회만으로 자료를 회수하지 않는다. */
    fun matchingSettlementAck(stream: MatchingResultStream): MatchingFundsSettledAck? {
        session.runningBounded()
        val currentResults = checkNotNull(session.results) { "result settlement requires a funds role" }
        return if (currentResults.matches(stream)) currentResults.ack(stream.marketId) else null
    }

    fun applyMatchingResult(
        result: MatchingResultEnvelope,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long = 0L,
    ): FundsResultReply = results.apply(result, appliedAt, settlementCalculator, atLogPosition)

    /** 같은 확정 로그 프레임 안의 결과를 순서대로 반영하고 적용이 끝난 순번까지만 확인한다. */
    fun applyMatchingResultBatch(
        batch: List<MatchingResultEnvelope>,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsResultReply = results.applyBatch(batch, appliedAt, settlementCalculator, atLogPosition)

    fun fundsRecoveryState(): FundsRoleRecoveryState = snapshot.fundsRecoveryState()

    /** 모든 후보를 검사한 뒤 금융과 전달 상태를 함께 게시한다. 실패한 소유자는 재사용하지 않는다. */
    fun restoreFundsRecoveryState(
        saved: FundsRoleRecoveryState,
        settlementCalculator: OrderSettlementCalculator,
    ) = recovery.restoreFundsRecoveryState(saved, settlementCalculator)

    /** 통합 조율자가 읽는 값은 현재 가변 객체의 참조를 포함하지 않는다. */
    internal fun executionInput(command: ExecuteAdmission): BoundedFundingExecution? = execution.executionInput(command)

    internal fun liveOrder(
        marketId: MarketId,
        orderId: OrderId,
    ): TradingLiveOrderSnapshot? = execution.liveOrder(marketId, orderId)

    internal fun participantBalances(
        reservations: List<OrderReservation>,
        market: MarketDefinition,
    ): List<Balance> = session.runningBounded().settlementChecks.participantBalances(reservations, market)

    internal fun validateSettlementCurrent(settlement: OrderSettlementCandidate) =
        session.runningBounded().settlementChecks.validateSettlementCurrent(settlement)

    /** 검사를 마친 한 주문의 금융 효과와 진행만 함께 반영한다. 주문장은 통합 조율자가 소유한다. */
    internal fun applyExecution(
        input: BoundedFundingExecution,
        settlement: OrderSettlementCandidate,
        resting: Boolean,
        nextFeeRevenue: BigInteger?,
    ): List<OrderAdmissionInput> = execution.applyExecution(input, settlement, resting, nextFeeRevenue)

    internal fun block() = session.block()

    internal fun validateNoFillBalances(
        live: TradingLiveOrderSnapshot,
        context: TradingMarketContext,
    ) = session.runningBounded().settlementChecks.validateParticipantBalances(live.order, live.reservation, context)

    internal fun prepareFeeRevenue(
        settlement: OrderSettlementCandidate,
        feeAsset: AssetId,
    ): BigInteger? = session.runningBounded().settlementChecks.prepareFeeRevenue(settlement, feeAsset)

    fun quarantine(
        position: Long,
        reason: String,
    ) = session.quarantine(position, reason)

    fun boundedRetention(): TradingBoundedRetention = session.boundedRetention()

    fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance = session.currentBalance(userId, assetId)

    internal fun recoveryState(): BoundedFundingRecoveryState = snapshot.recoveryState()

    /** 크기가 제한된 설정 시장 벡터만 복사하므로 주문·이력 수가 늘어도 작업량은 일정하다. */
    fun progress(): BoundedTradingProgress = snapshot.progress()

    internal fun restoreRecoveryState(
        saved: BoundedFundingRecoveryState,
        settlementCalculator: OrderSettlementCalculator,
        restoreActiveDispatchBytes: Boolean = false,
        allowImmediateLimit: Boolean = false,
    ) = recovery.restoreRecoveryState(saved, settlementCalculator, restoreActiveDispatchBytes, allowImmediateLimit)
}
