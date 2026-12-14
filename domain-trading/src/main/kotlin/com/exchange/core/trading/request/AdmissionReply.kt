package com.exchange.core.trading.request

sealed class AdmissionReply {
    data class Recorded(
        val receipt: AdmissionReceipt,
        val newlyRecorded: Boolean,
    ) : AdmissionReply()

    data class Refused(
        val reason: String,
    ) : AdmissionReply()
}
