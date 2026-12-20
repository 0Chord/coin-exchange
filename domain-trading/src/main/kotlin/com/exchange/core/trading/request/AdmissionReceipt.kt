package com.exchange.core.trading.request

import com.exchange.core.common.OrderId
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.request.topology.PolicyStamp

/** 금융 후보/원장/과거 Balance를 참조하지 않는 최초 응답. */
data class AdmissionReceipt(
    val code: AdmissionCode,
    val orderId: OrderId? = null,
    val admissionSequence: Long? = null,
    val marketAdmissionSequence: Long? = null,
    val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    val reason: OrderAdmissionResult.Reason? = null,
    val stamp: PolicyStamp? = null,
) {
    init {
        when (code) {
            AdmissionCode.ACCEPTED -> {
                require(orderId != null && orderId.value.length <= 64 && orderId.value.all { it.code in 33..126 })
                require(admissionSequence != null && admissionSequence > 0)
                require(marketAdmissionSequence != null && marketAdmissionSequence > 0)
                require(reason == null && insufficientBalance == null)
            }

            AdmissionCode.REJECTED -> {
                require(orderId == null && admissionSequence == null && marketAdmissionSequence == null && reason != null)
                require((insufficientBalance != null) == (reason == OrderAdmissionResult.Reason.INSUFFICIENT_BALANCE))
                insufficientBalance?.let {
                    require(tradingTextBytes(it.assetId.value) in 1..MAX_TRADING_TEXT_BYTES)
                    require(it.required > it.available && it.shortfall.value == it.required.value - it.available.value)
                }
            }
        }
    }
}
