package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Message

internal object OrderWireChecks {
    private val SHA256 = Regex("[0-9a-f]{64}")

    fun fingerprint(value: String): String = value.also { require(it.matches(SHA256)) { "invalid topology SHA-256" } }

    fun text(value: String): String {
        require(value.isNotBlank() && '\u0000' !in value)
        return AdmissionMessageFormat.text(value)
    }

    /** 한 스트림 안에서 정책은 주문마다 다를 수 있으나 체결 단위와 마켓 순번은 같다. */
    fun sameStreamMarket(
        first: TradingMarketContext,
        next: TradingMarketContext,
    ): Boolean =
        if (first.stamp == null && next.stamp == null) {
            first == next
        } else {
            first.ordinal == next.ordinal && first.market.hasSameExecutionUnits(next.market)
        }

    /** 승인된 원주문만 검사한다. 취소·체결에서 바뀐 잔량은 최초 주문 한도와 무관하다. */
    fun requireOrderPolicy(
        market: MarketDefinition,
        order: OrderAdmissionInput,
    ) {
        if (market.orderPolicy == null && market.rules == null) return
        if (order.orderType == OrderType.LIMIT) {
            market.requireInitialLimit(requireNotNull(order.price), requireNotNull(order.quantity))
        } else {
            require(market.supportsMarketOrders())
            when (order.side) {
                Side.BUY -> market.requireInitialBudget(requireNotNull(order.quoteBudget))
                Side.SELL -> market.requireEntryQuantity(requireNotNull(order.quantity))
            }
        }
    }

    fun complete(
        message: Message,
        optional: Set<String> = emptySet(),
    ) {
        require(message.descriptorForType.fields.all { it.name in optional || message.hasField(it) }) {
            "missing split ${message.descriptorForType.name} field"
        }
    }

    fun known(message: Message) {
        AdmissionMessageFormat.verifyKnownFields(message)
        for ((_, value) in message.allFields) {
            fun check(field: Any) {
                when (field) {
                    is Message -> known(field)
                    is EnumValueDescriptor -> require(field.index >= 0) { "unknown split enum" }
                    is String -> text(field)
                }
            }
            if (value is List<*>) value.forEach { check(checkNotNull(it)) } else check(value)
        }
    }
}
