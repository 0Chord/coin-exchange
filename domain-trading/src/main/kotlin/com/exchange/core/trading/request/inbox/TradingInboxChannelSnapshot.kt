package com.exchange.core.trading.request.inbox

import com.exchange.core.common.UserId

data class TradingInboxChannelSnapshot(
    val userId: UserId,
    val channel: Int,
    val epoch: Long,
    val retiredThrough: Long,
    val processedThrough: Long,
    val entries: List<TradingInboxEntrySnapshot>,
    val cancelEntries: List<TradingCancelInboxEntrySnapshot> = emptyList(),
)
