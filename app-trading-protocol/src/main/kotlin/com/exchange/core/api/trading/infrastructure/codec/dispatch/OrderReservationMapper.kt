package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFeePolicy
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketContext
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderInput
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitReservation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitReservationStatus
import com.exchange.core.api.trading.infrastructure.codec.requireOrderInputFields
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyContextDecoder
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import com.exchange.core.api.trading.infrastructure.codec.generated.FeeTier as WireFeeTier
import com.exchange.core.api.trading.infrastructure.codec.generated.OrderType as WireOrderType
import com.exchange.core.api.trading.infrastructure.codec.generated.ProductType as WireProductType
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide
import com.exchange.core.api.trading.infrastructure.codec.generated.TimeInForce as WireTimeInForce

internal class OrderReservationMapper(
    private val inputContractVersion: Int,
) {
    private val policyDecoder = PolicyContextDecoder()

    fun order(value: OrderAdmissionInput): SplitOrderInput {
        if (value.timeInForce == TimeInForce.FOK) {
            require(inputContractVersion == 2 && value.orderType == OrderType.LIMIT) { "FOK requires split limit order contract 2" }
        }
        requireExpiry(value.orderType, value.timeInForce, value.expiresAtEpochMillis)
        val requestedQuantity = value.quantity
        require(requestedQuantity == null || requestedQuantity.value > 0)
        return SplitOrderInput
            .newBuilder()
            .setMarketId(OrderWireChecks.text(value.marketId.value))
            .setOrderId(OrderWireChecks.text(value.orderId.value))
            .setUserId(OrderWireChecks.text(value.userId.value))
            .setSide(WireSide.valueOf(value.side.name))
            .setOrderType(WireOrderType.valueOf(value.orderType.name))
            .setTimeInForce(WireTimeInForce.valueOf(value.timeInForce.name))
            .apply {
                value.price?.let { price = it.value }
                value.quantity?.let { quantity = it.value }
                value.quoteBudget?.let { quoteBudget = it.value }
                value.expiresAtEpochMillis?.let { expiresAtEpochMillis = it }
            }.build()
    }

    fun order(wire: SplitOrderInput): OrderAdmissionInput {
        require(
            wire.hasMarketId() && wire.hasOrderId() && wire.hasUserId() && wire.hasSide() && wire.hasOrderType() && wire.hasTimeInForce(),
        ) { "missing split SplitOrderInput field" }
        require(!wire.hasQuantity() || wire.quantity > 0)
        val orderType = OrderType.valueOf(wire.orderType.name)
        val timeInForce = TimeInForce.valueOf(wire.timeInForce.name)
        if (timeInForce == TimeInForce.FOK) {
            require(inputContractVersion == 2 && orderType == OrderType.LIMIT) { "FOK requires split limit order contract 2" }
        }
        val expiresAt = if (wire.hasExpiresAtEpochMillis()) wire.expiresAtEpochMillis else null
        requireExpiry(orderType, timeInForce, expiresAt)
        requireOrderInputFields(
            orderType,
            Side.valueOf(wire.side.name),
            wire.hasPrice(),
            wire.hasQuantity(),
            wire.hasQuoteBudget(),
        )
        return OrderAdmissionInput(
            MarketId(OrderWireChecks.text(wire.marketId)),
            OrderId(OrderWireChecks.text(wire.orderId)),
            UserId(OrderWireChecks.text(wire.userId)),
            Side.valueOf(wire.side.name),
            orderType,
            timeInForce,
            if (wire.hasPrice()) Price(wire.price) else null,
            if (wire.hasQuantity()) Quantity(wire.quantity) else null,
            if (wire.hasQuoteBudget()) Amount(wire.quoteBudget) else null,
            expiresAtEpochMillis = expiresAt,
        )
    }

    private fun requireExpiry(
        orderType: OrderType,
        timeInForce: TimeInForce,
        expiresAt: Long?,
    ) {
        if (timeInForce == TimeInForce.GTD) {
            require(inputContractVersion == 2 && orderType == OrderType.LIMIT && expiresAt != null) {
                "GTD requires an expiry and split limit order contract 2"
            }
        } else {
            require(expiresAt == null) { "only GTD may carry an expiry" }
        }
    }

    private fun fee(value: TradingFeePolicySnapshot): SplitFeePolicy =
        SplitFeePolicy
            .newBuilder()
            .setProductType(WireProductType.valueOf(value.productType.name))
            .apply {
                if (value.feeTier in FeeTier.entries) {
                    feeTier = WireFeeTier.valueOf(value.feeTier.name)
                } else {
                    require(inputContractVersion == 2)
                    tierId = OrderWireChecks.text(value.feeTier.name)
                }
            }.setScheduleVersion(value.scheduleVersion)
            .setMakerPpm(value.feeRates.makerFeeRate.partsPerMillion)
            .setTakerPpm(value.feeRates.takerFeeRate.partsPerMillion)
            .build()

    private fun fee(wire: SplitFeePolicy): TradingFeePolicySnapshot {
        require(wire.hasProductType() && wire.hasScheduleVersion() && wire.hasMakerPpm() && wire.hasTakerPpm()) {
            "missing split SplitFeePolicy field"
        }
        require(wire.hasFeeTier() != wire.hasTierId())
        val tier =
            if (wire.hasTierId()) {
                require(inputContractVersion == 2)
                FeeTier.of(wire.tierId).also { require(it !in FeeTier.entries) }
            } else {
                FeeTier.valueOf(wire.feeTier.name)
            }
        return TradingFeePolicySnapshot(
            FeeProductType.valueOf(wire.productType.name),
            tier,
            wire.scheduleVersion,
            MakerTakerFeeRates(FeeRate(wire.makerPpm), FeeRate(wire.takerPpm)),
        )
    }

    fun context(value: TradingMarketContext): SplitMarketContext {
        require(value.ordinal >= 0)
        val market = value.market
        if (value.stamp != null) {
            require(inputContractVersion == 2)
            val bytes = PolicyCodec.encodeContext(value)
            require(bytes.size in 1..PolicyCodec.MAX_CONTEXT_BYTES)
            return SplitMarketContext.newBuilder().setPolicyContext(ByteString.copyFrom(bytes)).build()
        }
        require(!market.rules.isPublished && market.entryStep == market.quantityStep && value.feePolicySnapshot.feeTier in FeeTier.entries)
        return SplitMarketContext
            .newBuilder()
            .setMarketId(OrderWireChecks.text(market.marketId.value))
            .setBaseAssetId(OrderWireChecks.text(market.baseAssetId.value))
            .setQuoteAssetId(OrderWireChecks.text(market.quoteAssetId.value))
            .setBaseAssetScale(market.baseAssetScale)
            .setPriceTick(market.priceTick)
            .setQuantityStep(market.quantityStep)
            .setFeePolicy(fee(value.feePolicySnapshot))
            .setOrdinal(value.ordinal)
            .apply {
                market.marketOrderProtectionBps?.let { marketOrderProtectionBps = it }
                if (market.rules.isConfigured) {
                    initialOrderRules = ByteString.copyFrom(PolicyCodec.encodeInitialRules(market.rules))
                }
            }.build()
    }

    fun context(wire: SplitMarketContext): TradingMarketContext {
        if (wire.hasPolicyContext()) {
            require(wire.policyContext.size() in 1..PolicyCodec.MAX_CONTEXT_BYTES)
            val policyOnlySize = CodedOutputStream.computeBytesSize(SplitMarketContext.POLICY_CONTEXT_FIELD_NUMBER, wire.policyContext)
            require(inputContractVersion == 2 && wire.serializedSize == policyOnlySize) { "ambiguous policy context" }
            return policyDecoder.decode(wire.policyContext.toByteArray())
        }
        require(!wire.feePolicy.hasTierId())
        require(
            wire.hasMarketId() && wire.hasBaseAssetId() && wire.hasQuoteAssetId() && wire.hasBaseAssetScale() &&
                wire.hasPriceTick() && wire.hasQuantityStep() && wire.hasFeePolicy() && wire.hasOrdinal(),
        ) { "missing split SplitMarketContext field" }
        require(wire.ordinal >= 0)
        return TradingMarketContext(
            MarketDefinition(
                MarketId(OrderWireChecks.text(wire.marketId)),
                AssetId(OrderWireChecks.text(wire.baseAssetId)),
                AssetId(OrderWireChecks.text(wire.quoteAssetId)),
                wire.baseAssetScale,
                wire.priceTick,
                wire.quantityStep,
                if (wire.hasMarketOrderProtectionBps()) wire.marketOrderProtectionBps else null,
                if (wire.hasInitialOrderRules()) {
                    PolicyCodec.decodeInitialRules(wire.initialOrderRules.toByteArray())
                } else {
                    OrderRules.fixed(wire.priceTick)
                },
            ),
            fee(wire.feePolicy),
            wire.ordinal,
        )
    }

    fun reservation(value: OrderReservation): SplitReservation {
        val builder =
            SplitReservation
                .newBuilder()
                .setMarketId(OrderWireChecks.text(value.marketId.value))
                .setOrderId(OrderWireChecks.text(value.orderId.value))
                .setUserId(OrderWireChecks.text(value.userId.value))
                .setSide(WireSide.valueOf(value.side.name))
                .setAssetId(OrderWireChecks.text(value.assetId.value))
                .setReservedAmount(value.reservedAmount.value)
                .setRemainingAmount(value.remainingAmount.value)
                .setFeePolicy(fee(value.feePolicySnapshot))
                .setInitialFeeReserveAmount(value.initialFeeReserveAmount.value)
                .setRemainingFeeReserveAmount(value.remainingFeeReserveAmount.value)
                .setStatus(SplitReservationStatus.valueOf("SPLIT_${value.status.name}"))
                .setFeeRemainder(value.feeRemainder.numerator)
        value.limitPrice?.let { builder.limitPrice = it.value }
        value.initialQuantity?.let { builder.initialQuantity = it.value }
        value.remainingQuantity?.let { builder.remainingQuantity = it.value }
        if (value.orderType != OrderType.LIMIT) builder.orderType = WireOrderType.valueOf(value.orderType.name)
        value.quoteBudget?.let { builder.quoteBudget = it.value }
        value.releasedAmount?.let { builder.releasedAmount = it.value }
        return builder.build()
    }

    fun reservation(wire: SplitReservation): OrderReservation {
        require(
            wire.hasMarketId() && wire.hasOrderId() && wire.hasUserId() && wire.hasSide() && wire.hasAssetId() &&
                wire.hasReservedAmount() && wire.hasRemainingAmount() && wire.hasFeePolicy() && wire.hasInitialFeeReserveAmount() &&
                wire.hasRemainingFeeReserveAmount() && wire.hasStatus() && wire.hasFeeRemainder(),
        ) { "missing split SplitReservation field" }
        return OrderReservation.restore(
            MarketId(OrderWireChecks.text(wire.marketId)),
            OrderId(OrderWireChecks.text(wire.orderId)),
            UserId(OrderWireChecks.text(wire.userId)),
            Side.valueOf(wire.side.name),
            AssetId(OrderWireChecks.text(wire.assetId)),
            if (wire.hasLimitPrice()) Price(wire.limitPrice) else null,
            if (wire.hasInitialQuantity()) Quantity(wire.initialQuantity) else null,
            if (wire.hasRemainingQuantity()) Quantity(wire.remainingQuantity) else null,
            Amount(wire.reservedAmount),
            Amount(wire.remainingAmount),
            fee(wire.feePolicy),
            Amount(wire.initialFeeReserveAmount),
            Amount(wire.remainingFeeReserveAmount),
            OrderReservationStatus.valueOf(wire.status.name.removePrefix("SPLIT_")),
            FeeRemainder(wire.feeRemainder),
            if (wire.hasReleasedAmount()) Amount(wire.releasedAmount) else null,
            if (wire.hasOrderType()) OrderType.valueOf(wire.orderType.name) else OrderType.LIMIT,
            if (wire.hasQuoteBudget()) Amount(wire.quoteBudget) else null,
        )
    }
}
