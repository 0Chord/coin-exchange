package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.SettlementLedgerTransactions
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState

internal object FundsSnapshotProjection {
    /** 순수 금융 소유자로 검증하며 통합 owner·주문장·파일 기록은 만들지 않는다. */
    fun validatedState(
        state: FundsRoleRecoveryState,
        resultLimits: FundsResultLimits = state.results?.limits ?: FundsResultLimits(),
    ): FundsRoleRecoveryState {
        val reserve = TradingFeeReserveCalculator()
        val reservation = OrderReservationCalculator(reserve)
        val owner =
            BoundedFundingState(
                OrderAdmissionCalculator(reservation),
                expectedManifest = state.configuration.manifest,
                dispatchConfiguration = state.configuration,
                resultLimits = resultLimits,
                persistRecoveryLedger = state.ledger != null,
            )
        val settlement =
            OrderSettlementCalculator(
                OrderFillSettlementCalculator(TradingFeeCalculator(), reserve),
                reservation,
                reserve,
                SettlementLedgerTransactions(),
            )
        owner.restoreFundsRecoveryState(state, settlement)
        return owner.fundsRecoveryState()
    }

    /** 바이트 계약은 재사용하되 통합 owner나 MatchingEngine은 생성하지 않는다. */
    fun financialProjection(saved: BoundedFundingRecoveryState) =
        TradingRecoveryState(
            saved.manifest,
            saved.lifecycle,
            saved.balances,
            saved.feeRevenueByAsset,
            saved.usedBalances,
            saved.preparations,
            saved.accounts,
            saved.liveOrders,
            saved.markets,
            MatchingCheckpoint(emptyList()),
            saved.inbox,
            saved.lastAdmissionSequence,
            saved.lastPreparationSequence,
            saved.preparationCanonicalBytes,
            saved.incident,
            saved.policySnapshot,
        )

    fun fundingProjection(saved: TradingRecoveryState) =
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
        )
}
