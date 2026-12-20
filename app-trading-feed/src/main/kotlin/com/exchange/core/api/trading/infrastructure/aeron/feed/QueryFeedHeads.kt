package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.history.query.QueryFactsProgress

internal class QueryFeedHeads(
    val admission: OrderQuerySourceProgress,
    val matching: Map<String, OrderQuerySourceProgress>,
    val financial: Map<String, Long>,
    val settlements: Map<String, QueryFactsProgress>,
    val verified: OrderQueryFeedProgress,
    val ledger: FundsLedgerProgress?,
)
