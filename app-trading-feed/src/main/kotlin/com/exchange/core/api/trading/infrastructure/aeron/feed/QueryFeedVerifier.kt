package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.trading.history.query.QueryFactsProgress

internal class QueryFeedVerifier(
    private val store: OrderQueryFeedStore,
    private val settlementEnabled: Boolean,
) {
    fun verify(
        progressBeforeSourceRead: OrderQueryFeedProgress,
        currentFundsDescription: OrderQuerySourceReply,
        matchingDescriptionByMarket: Map<String, OrderQuerySourceReply>,
    ): QueryFeedHeads {
        val admissionBounds = currentFundsDescription.progress.single { it.market == null }
        val matchingBounds =
            matchingDescriptionByMarket.mapValues { (market, description) ->
                description.progress.single { sourceProgress -> sourceProgress.market == market }
            }
        val fundsProgressByMarket =
            currentFundsDescription.progress.filter { it.market != null }.associate { sourceProgress ->
                checkNotNull(sourceProgress.market) to sourceProgress
            }
        val financialThroughByMarket = fundsProgressByMarket.mapValues { (_, progress) -> progress.financialThrough }
        val settlementsByMarket = verifySettlements(fundsProgressByMarket, progressBeforeSourceRead.settlementThrough)
        val verifiedProgress =
            store.verifySources(
                admission = boundsOf(admissionBounds),
                matching = matchingBounds.mapValues { (_, bounds) -> boundsOf(bounds) },
                financial = financialThroughByMarket,
                expectedBeforeRead = progressBeforeSourceRead,
            )
        if (verifiedProgress.lifecycle == OrderQueryLifecycle.BLOCKED) {
            throw FeedSourceConflict("query checkpoint is blocked")
        }
        return QueryFeedHeads(
            admissionBounds,
            matchingBounds,
            financialThroughByMarket,
            settlementsByMarket,
            verifiedProgress,
            currentFundsDescription.ledgerProgress,
        )
    }

    private fun verifySettlements(
        fundsProgressByMarket: Map<String, OrderQuerySourceProgress>,
        settlementCursorsBeforeRead: Map<String, Long>,
    ): Map<String, QueryFactsProgress> {
        if (!settlementEnabled) return emptyMap()
        require(fundsProgressByMarket.keys == settlementCursorsBeforeRead.keys)
        return fundsProgressByMarket.mapValues { (market, progress) ->
            val bounds = requireNotNull(progress.settlement) { "settlement progress is missing for $market" }
            require(bounds.issued == progress.financialThrough && bounds.retiredThrough in 0..bounds.issued)
            val beforeRead = settlementCursorsBeforeRead.getValue(market)
            require(beforeRead <= bounds.issued) { "settlement source prefix regressed for $market" }
            if (bounds.retiredThrough > beforeRead) {
                val latest = store.progress().settlementThrough.getValue(market)
                require(bounds.retiredThrough <= latest) { "settlement source prefix is missing for $market" }
            }
            bounds
        }
    }

    private fun boundsOf(progress: OrderQuerySourceProgress) =
        OrderQuerySourceBounds(
            issued = progress.issued,
            retiredThrough = progress.retiredThrough,
            completeFromGenesis = true,
        )
}
