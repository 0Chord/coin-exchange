package com.exchange.core.api.trading.infrastructure.codec.admission

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageReader
import com.exchange.core.api.trading.infrastructure.codec.generated.AdmissionCommand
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
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderPolicy
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import java.time.Instant
import com.exchange.core.api.trading.infrastructure.codec.generated.FeeTier as WireFeeTier
import com.exchange.core.api.trading.infrastructure.codec.generated.OrderType as WireOrderType
import com.exchange.core.api.trading.infrastructure.codec.generated.ProductType as WireProductType
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide
import com.exchange.core.api.trading.infrastructure.codec.generated.TimeInForce as WireTimeInForce

/** 기존 판단 입력을 변환한다. 접수 여부와 재전송 판단 순서는 접수 코어에 맡긴다. */
class AdmissionCommandCodec {
    // 완성된 불변 스냅샷을 게시한다. decoder가 경합하면 캐시 삽입은 누락될 수 있어도 값은 손상되지 않는다.
    @Volatile
    private var marketDefinitions: List<MarketDefinition> = emptyList()

    fun encode(command: AdmissionCommandPayload): ByteArray {
        require(command.market.rules == null && command.market.entryStep == command.market.quantityStep) {
            "dynamic order rules require split input contract 2"
        }
        require(command.order.timeInForce != TimeInForce.FOK && command.order.timeInForce != TimeInForce.GTD) {
            "FOK and GTD require split input contract 2"
        }
        val message =
            AdmissionCommand
                .newBuilder()
                .setSide(WireSide.valueOf(command.order.side.name))
                .setOrderType(WireOrderType.valueOf(command.order.orderType.name))
                .setTimeInForce(WireTimeInForce.valueOf(command.order.timeInForce.name))
                .setBaseAssetScale(command.market.baseAssetScale)
                .setProductType(WireProductType.valueOf(command.feePolicySnapshot.productType.name))
                .setFeeTier(WireFeeTier.valueOf(command.feePolicySnapshot.feeTier.name))
                .setScheduleVersion(command.feePolicySnapshot.scheduleVersion)
                .setMakerPpm(
                    command.feePolicySnapshot.feeRates.makerFeeRate.partsPerMillion
                        .toInt(),
                ).setTakerPpm(
                    command.feePolicySnapshot.feeRates.takerFeeRate.partsPerMillion
                        .toInt(),
                ).setOccurredAtEpochSecond(command.occurredAt.epochSecond)
                .setOccurredAtNano(command.occurredAt.nano)
                .setRequestId(AdmissionMessageFormat.text(command.requestId))
                .setUserId(AdmissionMessageFormat.text(command.order.userId.value))
                .setMarketId(AdmissionMessageFormat.text(command.order.marketId.value))
                .setOrderId(AdmissionMessageFormat.text(command.order.orderId.value))
                .setDefinitionMarketId(AdmissionMessageFormat.text(command.market.marketId.value))
                .setBaseAssetId(AdmissionMessageFormat.text(command.market.baseAssetId.value))
                .setQuoteAssetId(AdmissionMessageFormat.text(command.market.quoteAssetId.value))
                .setLedgerTransactionId(AdmissionMessageFormat.text(command.ledgerTransactionId))
                .setPriceTick(command.market.priceTick)
                .setQuantityStep(command.market.quantityStep)
                .apply {
                    command.order.price?.let { price = it.value }
                    command.order.quantity?.let { quantity = it.value }
                    command.order.quoteBudget?.let { quoteBudget = it.value }
                    command.market.marketOrderProtectionBps?.let { marketOrderProtectionBps = it }
                    command.market.orderPolicy?.let { orderPolicyCode = it.code }
                }.build()
        return AdmissionMessageFormat.encode(AdmissionMessageFormat.COMMAND, message)
    }

    /** 과거 v2에서 업무 거절된 명령도 재생해야 하므로 전달된 가격과 수량을 그대로 복원한다. */
    fun decode(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): AdmissionCommandPayload =
        AdmissionMessageFormat.readValues {
            val reader = AdmissionMessageReader(bytes, offset, length)
            AdmissionMessageFormat.verify(reader.kind == AdmissionMessageFormat.COMMAND, "명령 메시지가 아닙니다")
            val message = reader.parse(AdmissionCommand.parser())
            require(message.timeInForce != WireTimeInForce.FOK && message.timeInForce != WireTimeInForce.GTD) {
                "FOK and GTD require split input contract 2"
            }
            AdmissionMessageFormat.verify(
                message.hasSide() && message.hasOrderType() && message.hasTimeInForce() &&
                    message.hasBaseAssetScale() &&
                    message.hasProductType() && message.hasFeeTier() && message.hasScheduleVersion() &&
                    message.hasMakerPpm() && message.hasTakerPpm() && message.hasOccurredAtEpochSecond() &&
                    message.hasOccurredAtNano() && message.hasRequestId() && message.hasUserId() &&
                    message.hasMarketId() && message.hasOrderId() && message.hasDefinitionMarketId() &&
                    message.hasBaseAssetId() && message.hasQuoteAssetId() && message.hasLedgerTransactionId(),
                "명령의 필수 필드가 누락됐습니다",
            )
            AdmissionMessageFormat.verify(
                message.hasPriceTick() == message.hasQuantityStep(),
                "가격·수량 단위는 함께 존재하거나 함께 생략해야 합니다",
            )
            if (message.hasOrderPolicyCode()) {
                AdmissionMessageFormat.verify(message.hasPriceTick(), "주문 정책에는 가격·수량 단위가 필요합니다")
                reader.verifyCodeField(AdmissionCommand.ORDER_POLICY_CODE_FIELD_NUMBER, allowDuplicate = false)
            }
            AdmissionMessageFormat.verify(message.occurredAtNano in 0..999_999_999, "나노초 범위가 잘못됐습니다")
            val legacyOrderFields = message.hasPrice() && message.hasQuantity() && !message.hasQuoteBudget()
            if (!legacyOrderFields) {
                requireOrderInputFields(
                    OrderType.valueOf(message.orderType.name),
                    Side.valueOf(message.side.name),
                    message.hasPrice(),
                    message.hasQuantity(),
                    message.hasQuoteBudget(),
                )
            }
            AdmissionCommandPayload(
                AdmissionMessageFormat.text(message.requestId),
                OrderAdmissionInput(
                    MarketId(AdmissionMessageFormat.text(message.marketId)),
                    OrderId(AdmissionMessageFormat.text(message.orderId)),
                    UserId(AdmissionMessageFormat.text(message.userId)),
                    Side.valueOf(message.side.name),
                    OrderType.valueOf(message.orderType.name),
                    TimeInForce.valueOf(message.timeInForce.name),
                    if (message.hasPrice()) Price(message.price) else null,
                    if (message.hasQuantity()) Quantity(message.quantity) else null,
                    if (message.hasQuoteBudget()) Amount(message.quoteBudget) else null,
                ),
                marketDefinition(message),
                TradingFeePolicySnapshot(
                    FeeProductType.valueOf(message.productType.name),
                    FeeTier.valueOf(message.feeTier.name),
                    message.scheduleVersion,
                    MakerTakerFeeRates(FeeRate(message.makerPpm.toLong()), FeeRate(message.takerPpm.toLong())),
                ),
                AdmissionMessageFormat.text(message.ledgerTransactionId),
                Instant.ofEpochSecond(message.occurredAtEpochSecond, message.occurredAtNano.toLong()),
            )
        }

    /** 유효한 정의만 재사용한다. 문자열 검증은 캐시 적중 시에도 수행한다. */
    private fun marketDefinition(message: AdmissionCommand): MarketDefinition {
        val marketId = AdmissionMessageFormat.text(message.definitionMarketId)
        val baseAssetId = AdmissionMessageFormat.text(message.baseAssetId)
        val quoteAssetId = AdmissionMessageFormat.text(message.quoteAssetId)
        val scale = message.baseAssetScale
        val priceTick = if (message.hasPriceTick()) message.priceTick else 1L
        val quantityStep = if (message.hasQuantityStep()) message.quantityStep else legacyQuantitySteps.getOrNull(scale)
        val protectionBps = if (message.hasMarketOrderProtectionBps()) message.marketOrderProtectionBps else null
        val orderPolicy = if (message.hasOrderPolicyCode()) OrderPolicy.fromCode(message.orderPolicyCode) else null
        val previous = marketDefinitions
        for (definition in previous) {
            if (definition.marketId.value == marketId && definition.baseAssetId.value == baseAssetId &&
                definition.quoteAssetId.value == quoteAssetId && definition.baseAssetScale == scale &&
                definition.priceTick == priceTick && definition.quantityStep == quantityStep &&
                definition.marketOrderProtectionBps == protectionBps && definition.orderPolicy == orderPolicy
            ) {
                return definition
            }
        }
        val definition =
            if (message.hasPriceTick()) {
                MarketDefinition(
                    MarketId(marketId),
                    AssetId(baseAssetId),
                    AssetId(quoteAssetId),
                    scale,
                    priceTick = message.priceTick,
                    quantityStep = message.quantityStep,
                    marketOrderProtectionBps = protectionBps,
                    orderPolicy = orderPolicy,
                )
            } else {
                MarketDefinition(
                    MarketId(marketId),
                    AssetId(baseAssetId),
                    AssetId(quoteAssetId),
                    scale,
                    marketOrderProtectionBps = protectionBps,
                )
            }
        if (previous.size < MARKET_DEFINITION_CACHE_CAPACITY) marketDefinitions = previous + definition
        return definition
    }

    private companion object {
        const val MARKET_DEFINITION_CACHE_CAPACITY = 16
        val legacyQuantitySteps =
            LongArray(19).apply {
                this[0] = 1L
                for (index in 1 until size) this[index] = this[index - 1] * 10L
            }
    }
}
