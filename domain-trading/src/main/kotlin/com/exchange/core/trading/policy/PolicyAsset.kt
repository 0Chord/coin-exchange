package com.exchange.core.trading.policy

import com.exchange.core.common.AssetId

data class PolicyAsset(
    val assetId: AssetId,
    val scale: Int,
    val displayName: String,
    val enabled: Boolean,
)
