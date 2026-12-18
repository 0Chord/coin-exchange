package com.exchange.core.api.trading.infrastructure.codec.admission

import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision

/** 호출자에게 보내는 접수 확인 값. 내부 잔고·예약·원장 객체를 노출하지 않는다. */
sealed interface AdmissionResultPayload {
    val userId: String
    val requestId: String
    val marketId: String
    val orderId: String

    enum class Reason {
        UNSUPPORTED_ORDER_CONDITION,
        INVALID_QUANTITY,
        INVALID_ORDER_IDENTIFIER,
        UNREPRESENTABLE_RESERVATION,
        INSUFFICIENT_BALANCE,
        DUPLICATE_ORDER,
        INVALID_REQUEST_IDENTIFIER,
        REQUEST_CONTENT_CONFLICT,
        EXECUTION_CONTEXT_MISMATCH,
        ORDER_AMOUNT_OUT_OF_RANGE,
    }

    data class Accepted(
        override val userId: String,
        override val requestId: String,
        override val marketId: String,
        override val orderId: String,
        val sequence: Long,
    ) : AdmissionResultPayload

    data class Rejected(
        override val userId: String,
        override val requestId: String,
        override val marketId: String,
        override val orderId: String,
        val reason: Reason,
        val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    ) : AdmissionResultPayload

    companion object {
        fun from(
            command: AdmissionCommandPayload,
            result: AdmissionDecision,
        ): AdmissionResultPayload =
            when (result) {
                is AdmissionDecision.Accepted -> {
                    check(result.record.candidate.order == command.order) { "승인 결과가 현재 주문과 다릅니다" }
                    Accepted(
                        command.order.userId.value,
                        command.requestId,
                        command.order.marketId.value,
                        command.order.orderId.value,
                        result.record.sequence,
                    )
                }

                is AdmissionDecision.Rejected -> {
                    Rejected(
                        command.order.userId.value,
                        command.requestId,
                        command.order.marketId.value,
                        command.order.orderId.value,
                        when (result.reason) {
                            OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION -> Reason.UNSUPPORTED_ORDER_CONDITION
                            OrderAdmissionResult.Reason.INVALID_QUANTITY -> Reason.INVALID_QUANTITY
                            OrderAdmissionResult.Reason.INVALID_ORDER_IDENTIFIER -> Reason.INVALID_ORDER_IDENTIFIER
                            OrderAdmissionResult.Reason.UNREPRESENTABLE_RESERVATION -> Reason.UNREPRESENTABLE_RESERVATION
                            OrderAdmissionResult.Reason.INSUFFICIENT_BALANCE -> Reason.INSUFFICIENT_BALANCE
                            OrderAdmissionResult.Reason.DUPLICATE_ORDER -> Reason.DUPLICATE_ORDER
                            OrderAdmissionResult.Reason.INVALID_REQUEST_IDENTIFIER -> Reason.INVALID_REQUEST_IDENTIFIER
                            OrderAdmissionResult.Reason.REQUEST_CONTENT_CONFLICT -> Reason.REQUEST_CONTENT_CONFLICT
                            OrderAdmissionResult.Reason.EXPIRED_AT_ADMISSION -> error("GTD requires split input contract 2")
                            OrderAdmissionResult.Reason.MARKET_CLOSED -> error("dynamic market status requires split input contract 2")
                            OrderAdmissionResult.Reason.ORDER_AMOUNT_OUT_OF_RANGE -> Reason.ORDER_AMOUNT_OUT_OF_RANGE
                        },
                        result.insufficientBalance,
                    )
                }
            }
    }
}
