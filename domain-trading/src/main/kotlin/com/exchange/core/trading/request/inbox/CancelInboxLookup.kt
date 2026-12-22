package com.exchange.core.trading.request.inbox

import com.exchange.core.trading.request.CancelReceipt

sealed class CancelInboxLookup {
    data object Ready : CancelInboxLookup()

    data class Repeated(
        val receipt: CancelReceipt,
    ) : CancelInboxLookup()

    data class Rejected(
        val reason: InboxRejection,
    ) : CancelInboxLookup()
}
