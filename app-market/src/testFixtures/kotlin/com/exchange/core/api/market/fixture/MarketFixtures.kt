package com.exchange.core.api.market.fixture

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition

object MarketFixtures {
    val krwRulesDocument: String by lazy { requireNotNull(javaClass.getResource("/krw-markets.json")).readText() }

    const val BTC_DOCUMENT =
        """[{"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT","baseQuantityScale":8,""" +
            """"feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,""" +
            """"makerPartsPerMillion":0,"takerPartsPerMillion":0}}]"""

    val btcUsdt =
        ConfiguredMarket(
            market = MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), AssetId("USDT"), 8),
            feePolicySnapshot =
                TradingFeePolicySnapshot(
                    productType = FeeProductType.SPOT,
                    feeTier = FeeTier.NORMAL,
                    scheduleVersion = 1,
                    feeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO),
                ),
        )
    val btcOnly = MarketRegistry(listOf(btcUsdt))
}
