package com.exchange.core.api.market.infrastructure.configuration

import com.exchange.core.common.AssetId

fun parseLegacyAssetScales(value: String?): Map<AssetId, Int> {
    if (value == null) return emptyMap()

    val scales = linkedMapOf<AssetId, Int>()
    for (entry in value.split(',')) {
        val pair = entry.split('=', limit = 3)
        require(pair.size == 2) { "기존 자릿수는 자산=자릿수 형식으로 지정합니다" }
        val asset = AssetId(pair[0].trim())
        val scale = pair[1].trim().toInt()
        require(scale in 0..18 && asset !in scales) { "자산 자릿수가 올바르지 않거나 중복됐습니다" }
        scales[asset] = scale
    }
    return scales
}
