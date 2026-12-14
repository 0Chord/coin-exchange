package com.exchange.core.trading.request.inbox

import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReceipt

data class TradingCancelInboxEntrySnapshot(
    val sequence: Long,
    val intent: CancelIntent,
    val receipt: CancelReceipt,
)
