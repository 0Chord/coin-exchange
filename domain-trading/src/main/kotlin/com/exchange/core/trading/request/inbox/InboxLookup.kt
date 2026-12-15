package com.exchange.core.trading.request.inbox

import com.exchange.core.trading.request.AdmissionReceipt

sealed class InboxLookup {
    data object Ready : InboxLookup()

    data class Repeated(
        val receipt: AdmissionReceipt,
    ) : InboxLookup()

    data class Rejected(
        val reason: InboxRejection,
    ) : InboxLookup()
}
