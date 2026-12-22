package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.tradingTextBytes

/** 보존 중에는 최초 예약 그대로다. 현재 reservation의 변경을 전달 원본에 반영하지 않는다. */
data class FundsOrderDispatch(
    val stream: FundsDispatchStream,
    val dispatchSequence: Long,
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val order: OrderAdmissionInput,
    val reservation: OrderReservation,
    val context: TradingMarketContext,
    val cancel: FundsCancelDispatch? = null,
    val inputContractVersion: Int = 1,
) {
    internal constructor(
        stream: FundsDispatchStream,
        dispatchSequence: Long,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
        admission: DispatchAdmission,
        reservation: OrderReservation,
        inputContractVersion: Int,
    ) : this(
        stream,
        dispatchSequence,
        admissionSequence,
        marketAdmissionSequence,
        admission.order,
        reservation,
        admission.context,
        inputContractVersion = inputContractVersion,
    ) {
        cachedDispatchCanonicalBytes = admission.dispatchBytes
    }

    val formatVersion: Int get() = inputContractVersion
    val isCancellation: Boolean get() = cancel != null
    val reservationId: String get() = TradingIdentifiers.reserve(stream.fundsLineage, admissionSequence)

    @Volatile
    private var verifiedPolicyOrigin = false

    /** 원본과 순번이 불변인 이 전달 건에만 유효하다. 복사 또는 역직렬화한 건은 다시 검증한다. */
    fun requirePolicyOrigin() {
        if (context.stamp == null || verifiedPolicyOrigin) return
        PolicyOrigin.requireBound(context, order, stream.fundsLineage, admissionSequence, marketAdmissionSequence)
        verifiedPolicyOrigin = true
    }

    @Volatile
    private var cachedDispatchCanonicalBytes = 0L

    val dispatchCanonicalBytes: Long
        get() {
            val cached = cachedDispatchCanonicalBytes
            if (cached != 0L) return cached
            val bytes =
                Math.addExact(
                    FundsDispatchCharge.dispatch(order, context),
                    cancel?.let { 96L + tradingTextBytes(it.requestToken.userId.value) } ?: 0L,
                )
            cachedDispatchCanonicalBytes = bytes
            return bytes
        }

    val activeCanonicalBytes: Long get() = FundsDispatchCharge.active(order, context)
}
