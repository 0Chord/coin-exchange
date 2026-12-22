package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryFreshness
import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.fill.OrderFillCursor
import com.exchange.core.api.trading.application.model.fill.OrderFillQueryResult
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderListQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQuerySnapshot
import com.exchange.core.api.trading.application.model.requireOrderQueryText
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryStore
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/** 부재 확정보다 읽기 오류, 준비 상태, 최소 접수 prefix 검사를 먼저 한다. */
open class OrderQueryUseCaseImpl(
    private val store: OrderQueryStore,
    private val readOrderBook: (String) -> PublicOrderBookQueryResult = { PublicOrderBookQueryResult(OrderQueryCode.QUERY_NOT_READY) },
) : OrderQueryUseCase {
    /** 저장된 값의 검증 실패는 HTTP 요청 오류와 구분한다. */
    @Transactional(readOnly = true)
    override fun get(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
    ): OrderQueryResult {
        validateInput(marketId, orderId, minAdmissionSequence)
        val snapshot =
            try {
                store.read(marketId, orderId).also { validateSnapshot(it, marketId, orderId) }
            } catch (_: OrderQueryUnavailableException) {
                return OrderQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            } catch (_: OrderQueryInconsistentException) {
                return OrderQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            } catch (_: IllegalArgumentException) {
                return OrderQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            }
        return resolveOrder(snapshot, minAdmissionSequence)
    }

    @Transactional(readOnly = true)
    override fun getUserOrders(
        userId: String,
        limit: Int,
        beforeAdmissionSequence: Long?,
    ): OrderListQueryResult {
        val maxAdmissionSequence = if (beforeAdmissionSequence == null) Long.MAX_VALUE else beforeAdmissionSequence - 1
        val snapshot =
            try {
                store.readUserOrders(userId = userId, maxAdmissionSequence = maxAdmissionSequence, maxRows = limit + 1)
            } catch (_: OrderQueryUnavailableException) {
                return OrderListQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            } catch (_: OrderQueryInconsistentException) {
                return OrderListQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            }
        val progress = snapshot.progress
        if (progress?.lifecycle != OrderQueryLifecycle.READY) {
            return OrderListQueryResult(OrderQueryCode.QUERY_NOT_READY, progress)
        }
        if (snapshot.orders.isEmpty() && progress.freshness == OrderQueryFreshness.LAGGING) {
            return OrderListQueryResult(OrderQueryCode.QUERY_CATCHING_UP, progress)
        }
        val orders = snapshot.orders.take(limit)
        val nextBeforeAdmissionSequence = if (snapshot.orders.size > limit) orders.last().admissionSequence else null
        return OrderListQueryResult(OrderQueryCode.ORDER_LIST_FOUND, progress, orders, nextBeforeAdmissionSequence)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    override fun getFills(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
        limit: Int,
        after: OrderFillCursor?,
    ): OrderFillQueryResult {
        validateInput(marketId, orderId, minAdmissionSequence)
        require(limit in 1..100) { "invalid fill page size" }
        val snapshot =
            try {
                val stored = store.readFills(marketId, orderId, minAdmissionSequence, limit, after)
                validateSnapshot(stored.order, marketId, orderId)
                stored
            } catch (_: OrderQueryUnavailableException) {
                return OrderFillQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            } catch (_: OrderQueryInconsistentException) {
                return OrderFillQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            } catch (_: IllegalArgumentException) {
                return OrderFillQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            }
        val order = resolveOrder(snapshot.order, minAdmissionSequence)
        if (!snapshot.settlementEnabled) return OrderFillQueryResult(OrderQueryCode.QUERY_NOT_READY, order.progress)
        if (order.code != OrderQueryCode.ORDER_FOUND) return OrderFillQueryResult(order.code, order.progress)
        return OrderFillQueryResult(
            code = order.code,
            progress = order.progress,
            fills = snapshot.fills,
            nextCursor = snapshot.nextCursor,
            settledFeeTotal = snapshot.settledFeeTotal,
        )
    }

    @Transactional(readOnly = true)
    override fun getLatestSettledTrade(marketId: String): LatestSettledTradeQueryResult {
        validateMarket(marketId)
        val snapshot =
            try {
                store.readLatestSettledTrade(marketId)
            } catch (_: OrderQueryUnavailableException) {
                return LatestSettledTradeQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            } catch (_: OrderQueryInconsistentException) {
                return LatestSettledTradeQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            }
        if (snapshot?.lifecycle == OrderQueryLifecycle.BLOCKED) {
            return LatestSettledTradeQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
        }
        if (snapshot?.lifecycle != OrderQueryLifecycle.READY || snapshot.settlementThrough == null) {
            return LatestSettledTradeQueryResult(OrderQueryCode.QUERY_NOT_READY)
        }

        val code = if (snapshot.trade == null) OrderQueryCode.NO_SETTLED_TRADE_AS_OF else OrderQueryCode.LATEST_SETTLED_TRADE
        return LatestSettledTradeQueryResult(
            code = code,
            marketId = marketId,
            asOfSettlementResultSequence = snapshot.settlementThrough,
            trade = snapshot.trade,
        )
    }

    override fun getOrderBook(marketId: String): PublicOrderBookQueryResult {
        validateMarket(marketId)
        return readOrderBook(marketId)
    }

    override fun validateInput(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
    ) {
        validateMarket(marketId)
        require(ORDER_ID.matches(orderId)) { "invalid order ID" }
        require(minAdmissionSequence >= 0) { "invalid minimum admission sequence" }
    }

    override fun validateUserOrderListInput(
        userId: String,
        limit: Int,
        beforeAdmissionSequence: Long?,
    ) {
        requireOrderQueryText(userId)
        require(limit in 1..100) { "invalid order page size" }
        require(beforeAdmissionSequence == null || beforeAdmissionSequence > 0) { "invalid order page cursor" }
    }

    private fun validateMarket(marketId: String) {
        store.namespace.validateMarket(marketId)
    }

    private fun resolveOrder(
        snapshot: OrderQuerySnapshot,
        minAdmissionSequence: Long,
    ): OrderQueryResult {
        val progress = snapshot.progress ?: return OrderQueryResult(OrderQueryCode.QUERY_NOT_READY)
        if (progress.lifecycle != OrderQueryLifecycle.READY) {
            return OrderQueryResult(OrderQueryCode.QUERY_NOT_READY, progress)
        }
        if (progress.coveredAdmissionSequence < minAdmissionSequence) {
            return OrderQueryResult(OrderQueryCode.QUERY_CATCHING_UP, progress)
        }
        snapshot.record?.let { return OrderQueryResult(OrderQueryCode.ORDER_FOUND, progress, it) }
        return OrderQueryResult(
            if (progress.freshness == OrderQueryFreshness.LAGGING) {
                OrderQueryCode.QUERY_CATCHING_UP
            } else {
                OrderQueryCode.ORDER_NOT_FOUND_AS_OF
            },
            progress,
        )
    }

    private fun validateSnapshot(
        snapshot: OrderQuerySnapshot,
        marketId: String,
        orderId: String,
    ) {
        snapshot.record?.let {
            val progress = requireNotNull(snapshot.progress) { "order exists without namespace progress" }
            store.namespace.requireRecord(it)
            require(it.marketId == marketId && it.orderId == orderId) { "snapshot contains a different order" }
            require(it.admissionSequence <= progress.coveredAdmissionSequence) { "order is ahead of the covered prefix" }
        }
    }

    private companion object {
        val ORDER_ID = Regex("O2[A-Za-z0-9_-]{32}")
    }
}
