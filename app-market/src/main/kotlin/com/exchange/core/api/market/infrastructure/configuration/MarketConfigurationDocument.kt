package com.exchange.core.api.market.infrastructure.configuration

import com.exchange.core.api.market.application.MarketConfigurationUseCase
import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.market.MarketDefinition
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

object MarketConfigurationDocument {
    private const val MARKETS_DOCUMENT = "market_configuration_release.markets_document"
    private const val MAX_MARKET_BYTES = MarketConfigurationUseCase.MAX_DOCUMENT_BYTES
    private const val MAX_MARKETS = 32

    private val marketJson =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    private val marketKeys = setOf("marketId", "baseAssetId", "quoteAssetId", "baseQuantityScale", "feePolicy")
    private val marketUnitKeys = setOf("priceTick", "quantityStep")
    private val policyKeys = setOf("productType", "feeTier", "scheduleVersion", "makerPartsPerMillion", "takerPartsPerMillion")

    /** DB에서 읽은 원문을 검증한다. 공백·순서·식별자를 정규화하거나 다른 내용으로 대체하지 않는다. */
    fun parse(raw: String): MarketRegistry {
        require(raw.length <= MAX_MARKET_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_MARKET_BYTES) {
            "$MARKETS_DOCUMENT: UTF-8 $MAX_MARKET_BYTES 바이트를 초과했습니다"
        }
        val root =
            try {
                marketJson.readTree(raw)
            } catch (error: JacksonException) {
                throw IllegalArgumentException("$MARKETS_DOCUMENT: JSON 형식 또는 중복 필드가 잘못됐습니다", error)
            }
        require(root != null && root.isArray && root.size() in 1..MAX_MARKETS) { "$MARKETS_DOCUMENT: 마켓 배열은 1~$MAX_MARKETS 개여야 합니다" }
        val contexts = root.mapIndexed { index, node -> readMarket(node, "$MARKETS_DOCUMENT[$index]") }
        require(contexts.map { it.market.marketId }.distinct().size == contexts.size) { "$MARKETS_DOCUMENT: 마켓 ID가 중복됐습니다" }
        return MarketRegistry(contexts)
    }

    private fun readMarket(
        node: JsonNode,
        location: String,
    ): ConfiguredMarket {
        require(node.isObject) { "$location: 객체가 필요합니다" }
        val hasMarketUnits = marketUnitKeys.any(node::has)
        val protectionKeys = if (node.has("marketOrderProtectionBps")) setOf("marketOrderProtectionBps") else emptySet()
        val scaleKeys = if (node.has("quoteAssetScale")) setOf("quoteAssetScale") else emptySet()
        requireFields(node, marketKeys + (if (hasMarketUnits) marketUnitKeys else emptySet()) + protectionKeys + scaleKeys, location)
        val quoteScale = if (scaleKeys.isEmpty()) null else integer(node, "quoteAssetScale", location).also { require(it in 0..18) }.toInt()
        val protectionBps =
            if (node.has("marketOrderProtectionBps")) {
                val value = integer(node, "marketOrderProtectionBps", location)
                require(value in 0..9_999) { "$location.marketOrderProtectionBps: 0~9999 정수가 필요합니다" }
                value.toInt()
            } else {
                null
            }
        val policy = node.path("feePolicy")
        val policyLocation = "$location.feePolicy"
        requireFields(policy, policyKeys, policyLocation)
        val scale = integer(node, "baseQuantityScale", location)
        require(scale in 0..18) { "$location.baseQuantityScale: 0~18 정수가 필요합니다" }
        try {
            val market =
                if (hasMarketUnits) {
                    MarketDefinition(
                        MarketId(text(node, "marketId", location)),
                        AssetId(text(node, "baseAssetId", location)),
                        AssetId(text(node, "quoteAssetId", location)),
                        scale.toInt(),
                        priceTick = integer(node, "priceTick", location),
                        quantityStep = integer(node, "quantityStep", location),
                        marketOrderProtectionBps = protectionBps,
                    )
                } else {
                    MarketDefinition(
                        MarketId(text(node, "marketId", location)),
                        AssetId(text(node, "baseAssetId", location)),
                        AssetId(text(node, "quoteAssetId", location)),
                        scale.toInt(),
                        marketOrderProtectionBps = protectionBps,
                    )
                }
            return ConfiguredMarket(
                market,
                TradingFeePolicySnapshot(
                    FeeProductType.valueOf(text(policy, "productType", policyLocation)),
                    FeeTier.valueOf(text(policy, "feeTier", policyLocation)),
                    integer(policy, "scheduleVersion", policyLocation),
                    MakerTakerFeeRates(
                        FeeRate(integer(policy, "makerPartsPerMillion", policyLocation)),
                        FeeRate(integer(policy, "takerPartsPerMillion", policyLocation)),
                    ),
                ),
                quoteAssetScale = quoteScale,
            )
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("$location: ${error.message}", error)
        }
    }

    private fun requireFields(
        node: JsonNode,
        expected: Set<String>,
        location: String,
    ) {
        require(node.isObject) { "$location: 객체가 필요합니다" }
        val actual = node.propertyNames().toSet()
        require(actual == expected) { "$location: 누락 필드=${expected - actual}, 알 수 없는 필드=${actual - expected}" }
    }

    private fun text(
        node: JsonNode,
        field: String,
        location: String,
    ): String {
        val value = node.path(field)
        require(value.isString) { "$location.$field: 문자열이 필요합니다" }
        return value.asString()
    }

    private fun integer(
        node: JsonNode,
        field: String,
        location: String,
    ): Long {
        val value = node.path(field)
        require(value.isIntegralNumber && value.canConvertToLong()) { "$location.$field: Long 범위의 정수가 필요합니다" }
        return value.longValue()
    }
}
