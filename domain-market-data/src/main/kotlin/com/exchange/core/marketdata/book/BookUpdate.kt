package com.exchange.core.marketdata.book

import com.exchange.core.common.MarketId

class BookUpdate(
    val marketId: MarketId,
    val resultSequence: Long,
    changes: List<BookLevelChange>,
) {
    val changes: List<BookLevelChange> = java.util.List.copyOf(changes)
}
