package com.exchange.core.trading.request.inbox

import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.OrderIntent

data class TradingInboxEntrySnapshot(
    val sequence: Long,
    val intent: OrderIntent,
    val receipt: AdmissionReceipt,
)
