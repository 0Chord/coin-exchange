package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.ArchivePositionRegressedException
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReconciliationStatus
import com.exchange.core.ledger.reconciliation.ReservationHold

internal class ArchiveCatchUpVerifier(
    private val store: OrderQueryFeedStore,
    private val projection: ArchiveProjectionCursor,
    private val protection: ProjectionProtection?,
    private val checkRunning: () -> Unit,
) {
    fun requireWithinCut(
        cut: SplitRemoteRecoveryCut?,
        durable: ArchiveWritePosition,
    ) {
        if (cut != null) {
            val protected = cut.progress
            require(
                durable.admissions <= protected.admissions && durable.matches.values.single() <= protected.results &&
                    durable.settlements.values.single() <= protected.settlements &&
                    durable.financial.values.single() <= protected.settlements &&
                    durable.ledger <= protected.ledger,
            ) { "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다" }
        }
    }

    fun verify(
        cut: SplitRemoteRecoveryCut?,
        saved: ArchiveWritePosition,
    ): Boolean {
        val financeMayLag = protection == null && projection.waitingForKafkaLedger
        if (!projection.queryCaughtUp || (!projection.financeCaughtUp && !financeMayLag)) return false
        val ordersSettled = protection == null || protectedOrdersSettled()
        if (cut != null) {
            val protected = cut.progress
            require(
                projection.admitted == protected.admissions && projection.protectedMarket.matched == protected.results &&
                    projection.protectedMarket.settled == protected.settlements &&
                    projection.ledgerThrough == protected.ledger,
            ) { "Archive의 업무 진행 위치와 외부 복원 범위가 다릅니다" }
        }
        return ordersSettled && verifyCatchUp(financeMayLag, saved)
    }

    private fun verifyCatchUp(
        financeMayLag: Boolean,
        saved: ArchiveWritePosition,
    ): Boolean {
        checkRunning()
        val progress = store.progress()
        require(progress.lifecycle != OrderQueryLifecycle.BLOCKED)
        val matched = projection.matchingHeads.mapValues { (_, head) -> head.matched }
        val settled = projection.matchingHeads.mapValues { (_, head) -> head.settled }
        checkRunning()
        val storedLedger = store.ledgerThrough()
        val beforeVerify = ArchiveWritePosition(saved.sourceIdentity, progress, storedLedger)
        if (beforeVerify.wentBackFrom(saved)) throw ArchivePositionRegressedException()
        val databaseAhead =
            projection.matchingHeads.any { (market, head) ->
                progress.matchingThrough.getValue(market) > head.matched ||
                    progress.settlementThrough.getValue(market) > head.settled || progress.financialThrough.getValue(market) > head.settled
            }
        if (progress.admissionThrough > projection.admitted || databaseAhead || storedLedger > projection.ledgerThrough) {
            require(protection == null) { "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다" }
            return false
        }
        require(progress.admissionThrough == projection.admitted && progress.matchingThrough == matched)
        if (!financeMayLag) {
            require(
                progress.settlementThrough == settled && progress.financialThrough == settled && storedLedger == projection.ledgerThrough,
            )
        }
        checkRunning()
        verifyLedger(storedLedger)
        checkRunning()
        val verified =
            store.verifySources(
                OrderQuerySourceBounds(projection.admitted, 0, completeFromGenesis = true),
                matched.mapValues { (_, through) -> OrderQuerySourceBounds(through, 0, completeFromGenesis = true) },
                settled,
                progress,
                beforeVerify,
            )
        return verified.lifecycle == OrderQueryLifecycle.READY
    }

    private fun verifyLedger(storedLedger: Long) {
        try {
            store.verifyLedgerPrefix(storedLedger)
            if (protection != null) reconcileProtectedLedger()
        } catch (error: OrderQueryLedgerException) {
            if (error.reason == OrderQueryRecoveryFailure.LEDGER_INCOMPLETE && store.ledgerThrough() < storedLedger) {
                throw ArchivePositionRegressedException(error)
            }
            throw error
        }
    }

    private fun protectedOrdersSettled(): Boolean {
        val fundsState = projection.funds.recoveryState(0)
        val bookState = projection.protectedArchive.projection.recoveryState(0)
        return fundsState.issued == bookState.issued &&
            fundsState.matchingAppliedThrough == bookState.issued && fundsState.resultThrough == bookState.resultThrough
    }

    private fun reconcileProtectedLedger() {
        val fundsOrders = ArrayList<OrderQueryRecoveryOrder>()
        val matchingOrders = ArrayList<OrderQueryRecoveryOrder>()
        val balances = ArrayList<Balance>()
        var nextOffset: Int? = 0
        while (nextOffset != null) {
            val page = projection.funds.recoveryState(nextOffset)
            fundsOrders.addAll(page.orders)
            balances.addAll(page.balances)
            nextOffset = page.nextOffset
        }
        nextOffset = 0
        while (nextOffset != null) {
            val page = projection.protectedArchive.projection.recoveryState(nextOffset)
            matchingOrders.addAll(page.orders)
            nextOffset = page.nextOffset
        }
        val expectedOrders = fundsOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        val actualOrders = matchingOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        require(expectedOrders.size == fundsOrders.size && actualOrders.size == matchingOrders.size && expectedOrders == actualOrders) {
            "외부 복원 범위의 자금 예약과 주문장이 일치하지 않습니다"
        }
        val definition =
            projection.contexts.values
                .single()
                .market
        val reservations =
            fundsOrders.map { order ->
                ReservationHold(
                    definition.marketId.value,
                    order.orderId.value,
                    order.userId,
                    checkNotNull(order.assetId),
                    "ACTIVE",
                    checkNotNull(order.hold).value,
                )
            }
        val scope = LedgerReconciliationScope(definition.marketId, definition.baseAssetId, definition.quoteAssetId)
        val progress = projection.funds.recoveryLedger()
        val report = store.reconcileLedger(scope, projection.fundsRead.position, progress, balances, reservations, checkRunning)
        require(report.status == ReconciliationStatus.MATCHED || (progress.issued == 0L && report.status == ReconciliationStatus.EMPTY)) {
            "외부 복원 범위의 잔고와 PostgreSQL 원장이 일치하지 않습니다"
        }
    }
}
