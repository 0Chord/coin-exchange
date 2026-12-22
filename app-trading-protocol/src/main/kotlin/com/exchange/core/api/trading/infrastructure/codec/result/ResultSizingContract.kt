package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.dispatch.PolicyDispatchSizing
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitLimitOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEffect
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResult
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelRejected
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelled
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderEnteredBook
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderInput
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultStream
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitTradeExecuted
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.HEADER_BYTES
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message

/** Protobuf 필드가 바뀌어도 계산한 상한에 최대 길이의 메시지가 들어가는지 버전별로 확인한다. */
internal class ResultSizingContract(
    private val inputContractVersion: Int,
) {
    fun verify() {
        val dispatch = maximum(SplitDispatch.getDefaultInstance()) as SplitDispatch
        verifyDispatch(dispatch)
        verifyDispatch(PolicyDispatchSizing.maximumInitial(dispatch))
        if (inputContractVersion == 2) verifyPolicyDispatch(dispatch)
        verifyEvents()
        val effect = maximum(SplitMatchingEffect.getDefaultInstance())
        check(effect.serializedSize - dispatch.serializedSize + 4 - 20 <= 32)
        if (inputContractVersion == 2) {
            val shared =
                (effect as SplitMatchingEffect)
                    .toBuilder()
                    .clearOrigin()
                    .setInputOrigin(true)
                    .build()
            check(shared.serializedSize <= effect.serializedSize)
        }
        verifyEnvelope()
    }

    /** 고정 크기에는 취소 ID 40자와 중첩 필드의 태그, 길이를 포함한다. v2는 요청 사용자와 순번도 포함한다. */
    private fun verifyDispatch(dispatch: SplitDispatch) {
        val size = dispatch.serializedSize - dispatch.context.initialOrderRules.size()
        if (inputContractVersion == 1) {
            check(stringFieldCount(dispatch.descriptorForType) == 11)
            check(size - 11 * 256 - (293 + 72) <= 256)
        } else {
            check(stringFieldCount(dispatch.descriptorForType) == 13)
            check(size - 12 * 256 - (293 + 96 + 72) <= 256)
        }
    }

    /** 동적 원본에서는 기존 마켓 필드가 사라지고 정책 원문과 등급 문자열은 논리 비용에 별도로 포함된다. */
    private fun verifyPolicyDispatch(fixed: SplitDispatch) {
        val dynamic = PolicyDispatchSizing.maximum(fixed)
        check(dynamic.serializedSize - PolicyDispatchSizing.chargedBytes - 9 * 256 - (293 + 96 + 72) <= 256)
    }

    private fun verifyEvents() {
        val trade = maximum(SplitTradeExecuted.getDefaultInstance()) as SplitTradeExecuted
        val entered = maximum(SplitOrderEnteredBook.getDefaultInstance()) as SplitOrderEnteredBook
        check(stringFieldCount(trade.descriptorForType) == 5 && stringFieldCount(entered.descriptorForType) == 3)
        check(trade.serializedSize - 5 * 256 + 8 - (36 + 5 * 4) <= 32)
        check(entered.serializedSize - 3 * 256 + 8 - (32 + 3 * 4) <= 32)
        val terminated = maximum(SplitMarketOrderTerminated.getDefaultInstance())
        check(stringFieldCount(terminated.descriptorForType) == 3)
        check(terminated.serializedSize - 3 * 256 + 8 - (88 + 3 * 4) <= 32)
        if (inputContractVersion == 2) {
            val limitTerminated = maximum(SplitLimitOrderTerminated.getDefaultInstance())
            check(stringFieldCount(limitTerminated.descriptorForType) == 2)
            check(limitTerminated.serializedSize - 2 * 256 + 8 - (24 + 2 * 4) <= 32)
            val cancelled = maximum(SplitOrderCancelled.getDefaultInstance())
            val rejected = maximum(SplitOrderCancelRejected.getDefaultInstance())
            check(stringFieldCount(cancelled.descriptorForType) == 3 && stringFieldCount(rejected.descriptorForType) == 4)
            check(cancelled.serializedSize - 3 * 256 + 8 - (20 + 3 * 4) <= 32)
            check(rejected.serializedSize - 4 * 256 + 8 - (12 + 4 * 4) <= 32)
        }
    }

    private fun verifyEnvelope() {
        val rootFields = SplitMatchingResult.getDescriptor().fields
        check(
            rootFields.map { it.name } ==
                listOf(
                    "format_version",
                    "stream",
                    "result_sequence",
                    "input",
                    "outcome",
                    "reason",
                    "engine_sequence_before",
                    "engine_sequence_after",
                    "event_count",
                    "events",
                    "effects",
                    "expired_at_epoch_millis",
                ),
        )
        check(rootFields.all { it.number < 16 })
        val stream = maximum(SplitResultStream.getDefaultInstance())
        check(stream.serializedSize + 4 + 9 * 11 + 4 + 4 + 11 + HEADER_BYTES <= 1_024)
    }

    private fun included(field: FieldDescriptor): Boolean {
        if (PolicyDispatchSizing.isDynamic(field)) return false
        if (field.containingType == SplitMatchingEffect.getDescriptor() && field.name == "input_origin") return false
        return inputContractVersion == 2 ||
            when (field.containingType) {
                SplitDispatch.getDescriptor() -> field.number < 9
                SplitOrderInput.getDescriptor() -> field.number < 10
                else -> true
            }
    }

    private fun maximum(message: Message): Message {
        val builder = message.toBuilder()
        for (field in message.descriptorForType.fields.filter(::included)) {
            check(!field.isRepeated)
            val value = maximumValue(builder, field)
            builder.setField(field, value)
        }
        return builder.build()
    }

    private fun maximumValue(
        builder: Message.Builder,
        field: FieldDescriptor,
    ): Any =
        when (field.javaType) {
            JavaType.INT -> {
                -1
            }

            JavaType.LONG -> {
                -1L
            }

            JavaType.STRING -> {
                val size = if (field.containingType.name == "SplitCancellation" && field.name == "cancel_id") 40 else 256
                "x".repeat(size)
            }

            JavaType.ENUM -> {
                field.enumType.values.maxBy { it.number }
            }

            JavaType.MESSAGE -> {
                maximum(builder.newBuilderForField(field).build())
            }

            else -> {
                error("unsupported result sizing field ${field.name}")
            }
        }

    private fun stringFieldCount(type: Descriptor): Int =
        type.fields.filter(::included).sumOf {
            when (it.javaType) {
                JavaType.STRING -> 1
                JavaType.MESSAGE -> stringFieldCount(it.messageType)
                else -> 0
            }
        }
}
