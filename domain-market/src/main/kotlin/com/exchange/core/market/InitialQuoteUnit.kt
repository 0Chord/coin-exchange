package com.exchange.core.market

import com.exchange.core.common.AssetId

@ConsistentCopyVisibility
data class InitialQuoteUnit internal constructor(
    val assetId: AssetId,
    val scale: Int,
) {
    init {
        require(scale in 0..18)
    }
}
