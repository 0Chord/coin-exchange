package com.exchange.core.trading.policy

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand

data class PolicyMarket(
    val marketId: MarketId,
    val baseAssetId: AssetId,
    val quoteAssetId: AssetId,
    val executionStep: Long,
    val entryStep: Long,
    val marketOrderProtectionBps: Int?,
    val status: PolicyMarketStatus,
    val marketRevision: Long,
    val bands: List<PriceTickBand>,
    val limits: List<PolicyLimit>,
    val scheduleId: String,
    val scheduleVersion: Long,
    val rates: Map<String, MakerTakerFeeRates>,
)
