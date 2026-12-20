package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFeePolicy
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketContext
import com.exchange.core.trading.policy.PolicyCodec
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.FieldDescriptor

/** 최초 호가표와 발행 정책은 서로 배타적이므로 전송 상한을 따로 계산한다. */
internal object PolicyDispatchSizing {
    private const val TIER_BYTES = 64
    val chargedBytes: Int get() = PolicyCodec.MAX_CONTEXT_BYTES + TIER_BYTES

    fun isDynamic(field: FieldDescriptor): Boolean =
        field == SplitMarketContext.getDescriptor().findFieldByNumber(SplitMarketContext.POLICY_CONTEXT_FIELD_NUMBER) ||
            field == SplitMarketContext.getDescriptor().findFieldByNumber(SplitMarketContext.INITIAL_ORDER_RULES_FIELD_NUMBER) ||
            field == SplitFeePolicy.getDescriptor().findFieldByNumber(SplitFeePolicy.TIER_ID_FIELD_NUMBER)

    fun maximumInitial(dispatch: SplitDispatch): SplitDispatch {
        val context = dispatch.context.toBuilder()
        context.initialOrderRules = ByteString.copyFrom(ByteArray(PolicyCodec.MAX_INITIAL_RULE_BYTES))
        return dispatch.toBuilder().setContext(context).build()
    }

    fun maximum(dispatch: SplitDispatch): SplitDispatch {
        val context = ByteString.copyFrom(ByteArray(PolicyCodec.MAX_CONTEXT_BYTES))
        val policy =
            dispatch.reservation.feePolicy
                .toBuilder()
                .clearFeeTier()
                .setTierId("X".repeat(TIER_BYTES))
        return dispatch
            .toBuilder()
            .setContext(SplitMarketContext.newBuilder().setPolicyContext(context))
            .setReservation(dispatch.reservation.toBuilder().setFeePolicy(policy))
            .build()
    }
}
