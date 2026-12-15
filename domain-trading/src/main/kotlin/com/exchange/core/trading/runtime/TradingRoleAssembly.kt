package com.exchange.core.trading.runtime

import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.matching.MatchingRole
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.settlement.OrderSettlementCalculator

/** 순수 메모리 조립만 수행한다. 이 객체에서 노드·통신·기록을 시작하지 않는다. */
object TradingRoleAssembly {
    fun funds(
        topology: TradingRoleTopology,
        declaration: TradingRoleDeclaration,
        admissionCalculator: OrderAdmissionCalculator,
        dispatchLimits: FundsDispatchLimits = FundsDispatchLimits.defaults(topology.fundsManifest),
        resultLimits: FundsResultLimits = FundsResultLimits(),
        inputContractVersion: Int = 1,
        queryRetention: QueryRetentionConfiguration? = null,
        persistRecoveryLedger: Boolean = false,
        archiveFacts: FundsArchiveFacts? = null,
        directDispatchReads: Boolean = false,
    ): BoundedFundingState {
        topology.validate(declaration, TradingServiceRole.FUNDS)
        return BoundedFundingState(
            admissionCalculator,
            expectedManifest = topology.fundsManifest,
            dispatchConfiguration = FundsDispatchConfiguration(topology, dispatchLimits, inputContractVersion, queryRetention),
            resultLimits = resultLimits,
            persistRecoveryLedger = persistRecoveryLedger,
            archiveFacts = archiveFacts,
            directDispatchReads = directDispatchReads,
        )
    }

    fun matching(
        topology: TradingRoleTopology,
        declaration: TradingRoleDeclaration,
    ): MatchingRole {
        topology.validate(declaration, TradingServiceRole.MATCHING)
        return MatchingRole(declaration.markets.map { it.market.marketId }.toSet())
    }

    /** 입력과 결과 전달 의무를 우회하지 않는 새 매칭 역할의 단일 상태 소유자다. */
    fun reservedMatching(
        topology: TradingRoleTopology,
        declaration: TradingRoleDeclaration,
        limits: MatchingIntakeLimits = MatchingIntakeLimits.defaults(topology, declaration),
        inputContractVersion: Int = 1,
        queryRetention: QueryRetentionConfiguration? = null,
        archiveQueryEnabled: Boolean = false,
    ): ReservedMatchingState =
        ReservedMatchingState(
            MatchingIntakeConfiguration(topology, declaration, limits, inputContractVersion, queryRetention, archiveQueryEnabled),
        )

    fun integrated(
        admissionCalculator: OrderAdmissionCalculator,
        settlementCalculator: OrderSettlementCalculator,
        historyStore: TradingHistoryStore? = null,
        historyBatchLimit: Int = 1_024,
        boundedMode: Boolean = false,
    ): TradingState = TradingState(admissionCalculator, settlementCalculator, historyStore, historyBatchLimit, boundedMode)
}
