package com.exchange.core.api.market.application.model

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.ListedMarket
import com.exchange.core.market.MarketDefinition

/** 노드 시작 전에 고정하는 개발 마켓의 자산·수량 단위·정책. 자금 상태는 담지 않는다. */
data class ConfiguredMarket(
    override val market: MarketDefinition,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    override val quoteAssetScale: Int? = null,
) : ListedMarket {
    init {
        require(quoteAssetScale == null || quoteAssetScale in 0..18)
        require(feePolicySnapshot.productType == FeeProductType.SPOT) { "개발 접수에는 현물 수수료 정책이 필요합니다" }
        listOf(market.marketId.value, market.baseAssetId.value, market.quoteAssetId.value).forEach {
            require(Charsets.UTF_8.newEncoder().canEncode(it)) { "잘못된 UTF-8 원본 문자열입니다" }
            require('\u0000' !in it && it.codePointCount(0, it.length) <= 64) { "개발 마켓 식별자가 잘못됐습니다" }
        }
        require(':' !in market.baseAssetId.value && ':' !in market.quoteAssetId.value) { "개발 자산 식별자에는 콜론을 쓸 수 없습니다" }
    }

    internal fun hasQueryableIdentifiers(): Boolean {
        val id = market.marketId.value
        return id == id.trim() && ',' !in id && id.none(Char::isISOControl) &&
            market.baseAssetId.value.none(Char::isISOControl) && market.quoteAssetId.value.none(Char::isISOControl)
    }

    companion object {
        val BTC_USDT =
            ConfiguredMarket(
                MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), AssetId("USDT"), 8),
                TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)),
            )
    }
}
