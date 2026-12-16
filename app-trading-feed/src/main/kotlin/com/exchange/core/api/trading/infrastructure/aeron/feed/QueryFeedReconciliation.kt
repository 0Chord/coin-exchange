package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReconciliationStatus
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.slf4j.Logger

internal class QueryFeedReconciliation(
    private val store: OrderQueryFeedStore,
    private val consumerId: String,
    private val recoveryGate: OrderQueryRecoveryListener,
    private val logger: Logger,
) {
    fun reconcileRecovery(
        fundsClient: OrderQuerySourceClient,
        matchingClient: OrderQuerySourceClient,
        topology: String,
        stream: MatchingResultStream,
        scope: LedgerReconciliationScope,
    ) {
        val initialTerms = fundsClient.leadershipTermId to matchingClient.leadershipTermId
        val fundsReply = describeRecovery(fundsClient, TradingServiceRole.FUNDS, topology, stream.fundsLineage) ?: return
        val funds = checkNotNull(fundsReply.recovery)
        val ledger = checkNotNull(fundsReply.ledgerProgress)
        val matchingReply = describeRecovery(matchingClient, TradingServiceRole.MATCHING, topology, stream.matchingLineage) ?: return
        val matching = checkNotNull(matchingReply.recovery)
        val terms = fundsClient.leadershipTermId to matchingClient.leadershipTermId
        if (initialTerms != terms) return
        val storedThrough = store.ledgerThrough()
        if (funds.issued < matching.matchingAppliedThrough ||
            funds.matchingAppliedThrough > matching.matchingAppliedThrough ||
            funds.resultThrough > matching.resultThrough ||
            storedThrough > ledger.issued
        ) {
            val latest = describeRecovery(fundsClient, TradingServiceRole.FUNDS, topology, stream.fundsLineage) ?: return
            matchingClient.poll()
            if (terms == (fundsClient.leadershipTermId to matchingClient.leadershipTermId) &&
                sameFinancialState(funds, checkNotNull(latest.recovery)) && latest.ledgerProgress == ledger
            ) {
                throw OrderQueryLedgerException(OrderQueryRecoveryFailure.SOURCE_PROGRESS_MISMATCH, "자금·매칭·DB의 확정 순서가 모순된다")
            }
            return
        }
        if (funds.issued != funds.matchingAppliedThrough ||
            funds.issued != matching.matchingAppliedThrough ||
            funds.resultThrough != matching.resultThrough ||
            storedThrough < ledger.issued
        ) {
            return
        }

        val expectedOrders = funds.orders.associate { it.orderId to (it.userId to it.remainingQuantity) }
        val matchingOrders = matching.orders.associate { it.orderId to (it.userId to it.remainingQuantity) }
        val ordersMatch =
            expectedOrders.size == funds.orders.size && matchingOrders.size == matching.orders.size && expectedOrders == matchingOrders
        val reservations =
            funds.orders.map { order ->
                ReservationHold(
                    scope.marketId.value,
                    order.orderId.value,
                    order.userId,
                    checkNotNull(order.assetId),
                    "ACTIVE",
                    checkNotNull(order.hold).value,
                )
            }
        val report =
            store.reconcileLedger(
                scope = scope,
                logPosition = funds.logPosition,
                ledger = ledger,
                balances = funds.balances,
                reservations = reservations,
                onReadProgress = {
                    fundsClient.poll()
                    matchingClient.poll()
                },
            )
        val currentReply = describeRecovery(fundsClient, TradingServiceRole.FUNDS, topology, stream.fundsLineage) ?: return
        val currentFunds = checkNotNull(currentReply.recovery)
        matchingClient.poll()
        if (terms != (fundsClient.leadershipTermId to matchingClient.leadershipTermId) ||
            !sameFinancialState(funds, currentFunds) || currentReply.ledgerProgress != ledger
        ) {
            return
        }

        val failure =
            when {
                !ordersMatch -> OrderQueryRecoveryFailure.ORDERS_MISMATCH
                report.status == ReconciliationStatus.MATCHED -> null
                report.status == ReconciliationStatus.EMPTY && ledger.issued == 0L && funds.orders.isEmpty() -> null
                else -> OrderQueryRecoveryFailure.BALANCE_MISMATCH
            }
        val verdict =
            OrderQueryRecoveryVerdict(
                status = if (failure == null) OrderQueryRecoveryStatus.READY else OrderQueryRecoveryStatus.BLOCKED,
                reason = failure,
                logPosition = funds.logPosition,
                ledgerThrough = ledger.issued,
                differences = report.differences,
            )
        recoveryGate.publish(verdict, fundsLeadershipTermId = terms.first)
    }

    private fun sameFinancialState(
        first: OrderQueryRecovery,
        current: OrderQueryRecovery,
    ): Boolean = first.copy(logPosition = current.logPosition) == current

    private fun describeRecovery(
        client: OrderQuerySourceClient,
        role: TradingServiceRole,
        topology: String,
        lineage: ClusterLineage,
    ): OrderQuerySourceReply? {
        val term = client.leadershipTermId
        val firstReply = readRecoveryPage(client, role, topology, lineage, offset = 0) ?: return null
        val first = checkNotNull(firstReply.recovery)
        var offset = first.nextOffset ?: return firstReply
        val orders = first.orders.toMutableList()
        val balances = first.balances.toMutableList()
        while (true) {
            if (offset != orders.size + balances.size || offset == 0) {
                throw OrderQueryLedgerException(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE, "복구 상태 페이지 위치가 다르다")
            }
            val pageReply = readRecoveryPage(client, role, topology, lineage, offset) ?: return null
            val page = checkNotNull(pageReply.recovery)
            if (client.leadershipTermId != term || page.issued != first.issued ||
                page.matchingAppliedThrough != first.matchingAppliedThrough || page.resultThrough != first.resultThrough ||
                pageReply.ledgerProgress != firstReply.ledgerProgress
            ) {
                return null
            }
            orders.addAll(page.orders)
            balances.addAll(page.balances)
            offset = page.nextOffset ?: break
        }
        return firstReply.copy(recovery = first.copy(orders = orders, balances = balances, nextOffset = null))
    }

    private fun readRecoveryPage(
        client: OrderQuerySourceClient,
        role: TradingServiceRole,
        topology: String,
        lineage: ClusterLineage,
        offset: Int,
    ): OrderQuerySourceReply? {
        val reply = client.request(OrderQuerySourceCommand.DescribeRecovery(consumerId, offset))
        if (reply.code == "RECOVERY_CHANGED") return null
        if (reply.code == "NOT_READY") throw IllegalStateException("query recovery source is not ready")
        val recovery = reply.recovery
        if (reply.code != "RECOVERY" || reply.role != role || reply.lineage != lineage ||
            reply.topologySha256 != topology || recovery == null
        ) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE, "복구 상태를 읽을 수 없다 (${reply.code})")
        }
        val validOrders =
            if (role == TradingServiceRole.FUNDS) {
                recovery.orders.all { it.assetId != null && it.hold != null }
            } else {
                recovery.balances.isEmpty() && recovery.orders.all { it.remainingQuantity != null && it.assetId == null && it.hold == null }
            }
        if (!validOrders) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE, "복구 주문의 수량·예약 증거가 역할과 다르다")
        }
        return reply
    }

    fun blockLedgerRecovery(failure: OrderQueryLedgerException) {
        recoveryGate.publish(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED, failure.reason))
        logger.warn("자금 원장 대사 차단: {}", failure.message)
    }
}
