package com.exchange.core.order

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import java.math.BigInteger

/**
 * @property baseAssetScale base 자산 수량을 최소 단위로 표현할 때 사용하는 소수 자릿수. BTC는 8이다.
 * @property quantityStep 수량의 간격. 기본값은 base 자산 1단위다.
 * @property marketOrderProtectionBps 매칭 시작 시 최우선 반대 호가 기준의 보호 비율. null이면 시장가 주문을 받지 않는다.
 */
data class MarketDefinition(
    val marketId: MarketId,
    val baseAssetId: AssetId,
    val quoteAssetId: AssetId,
    val baseAssetScale: Int,
    val priceTick: Long = 1,
    val quantityStep: Long = defaultQuantityStep(baseAssetScale),
    val marketOrderProtectionBps: Int? = null,
) {
    init {
        require(baseAssetId != quoteAssetId) {
            "base asset and quote asset must be different"
        }

        require(baseAssetScale in 0..18) {
            "baseAssetScale must be between 0 and 18"
        }

        require(priceTick > 0) { "priceTick must be positive" }
        require(quantityStep > 0) { "quantityStep must be positive" }
        require(marketOrderProtectionBps == null || marketOrderProtectionBps in 0..9_999) {
            "market order protection must be between 0 and 9999 basis points"
        }

        // 모든 허용 가격과 부분 체결 수량의 곱이 quote 최소 단위로 정확히 나뉘어야 한다.
        val minimumQuoteNumerator = BigInteger.valueOf(priceTick).multiply(BigInteger.valueOf(quantityStep))
        require(minimumQuoteNumerator.mod(BigInteger.TEN.pow(baseAssetScale)) == BigInteger.ZERO) {
            "priceTick and quantityStep must produce an exact quote amount"
        }
    }

    /** 가격과 수량의 간격을 검사한다. 남은 수량이 0인 경우도 허용한다. */
    fun requireOrderUnits(
        price: Price,
        quantity: Quantity,
    ) {
        require(price.value % priceTick == 0L) { "order price must align with market price tick" }
        requireQuantityUnits(quantity)
    }

    fun requireQuantityUnits(quantity: Quantity) {
        require(quantity.value % quantityStep == 0L) { "order quantity must align with market quantity step" }
    }
}

private fun defaultQuantityStep(baseAssetScale: Int): Long {
    require(baseAssetScale in 0..18) { "baseAssetScale must be between 0 and 18" }
    return BigInteger.TEN.pow(baseAssetScale).longValueExact()
}
