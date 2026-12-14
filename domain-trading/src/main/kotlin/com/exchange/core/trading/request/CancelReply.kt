package com.exchange.core.trading.request

/** 최초 접수 응답과 업무 완료는 별개다. */
sealed class CancelReply {
    data class Recorded(
        val receipt: CancelReceipt,
        val newlyRecorded: Boolean,
    ) : CancelReply()

    data class Refused(
        val reason: String,
    ) : CancelReply()
}
