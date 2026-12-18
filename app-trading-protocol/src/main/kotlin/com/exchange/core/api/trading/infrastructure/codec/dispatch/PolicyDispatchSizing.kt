package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFeePolicy
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketContext
import com.exchange.core.trading.policy.PolicyCodec
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.FieldDescriptor

/** 합성한 최대 원본에서 레거시 필드와 동적 정책 필드가 동시에 등장하지 않게 한다. */
internal object PolicyDispatchSizing {
    private const val TIER_BYTES = 64
    val chargedBytes: Int get() = PolicyCodec.MAX_CONTEXT_BYTES + TIER_BYTES

    fun isDynamic(field: FieldDescriptor): Boolean =
        field == SplitMarketContext.getDescriptor().findFieldByNumber(SplitMarketContext.POLICY_CONTEXT_FIELD_NUMBER) ||
            field == SplitFeePolicy.getDescriptor().findFieldByNumber(SplitFeePolicy.TIER_ID_FIELD_NUMBER)

    fun maximum(legacy: SplitDispatch): SplitDispatch {
        val context = ByteString.copyFrom(ByteArray(PolicyCodec.MAX_CONTEXT_BYTES))
        val policy =
            legacy.reservation.feePolicy
                .toBuilder()
                .clearFeeTier()
                .setTierId("X".repeat(TIER_BYTES))
        return legacy
            .toBuilder()
            .setContext(SplitMarketContext.newBuilder().setPolicyContext(context))
            .setReservation(legacy.reservation.toBuilder().setFeePolicy(policy))
            .build()
    }
}
