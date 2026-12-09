package com.exchange.core.order

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import java.math.BigInteger

/**
 * 하나의 market을 구성하는 자산 정보.
 *
 * BTC-KRW 기준:
 * - base asset: BTC
 * - quote asset: KRW
 *
 * @property marketId 마켓 식별자. 예: `BTC-KRW`
 * @property baseAssetId 거래 대상 자산. 예: BTC
 * @property quoteAssetId 가격과 대금을 표현하는 자산. 예: KRW
 * @property baseAssetScale base 자산 수량을 최소 단위로 표현할 때 사용하는 소수점 자릿수.
 * 예를 들어 BTC가 8이면 1 BTC는 100,000,000 최소 단위다
 * @property priceTick 허용 가격의 간격. 가격은 이 값의 배수여야 한다
 * @property quantityStep 허용 수량의 간격. 최소 체결 수량도 이 값의 배수여야 한다.
 * 생략하면 base 자산 1단위로 제한한다. 소수 수량을 허용하려면 가격 간격과 함께 명시한다
 * @property marketOrderProtectionBps 매칭 시작 시 최우선 반대 호가에 적용할 보호 비율. null이면 시장가는 비활성이다.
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

    /** 주문·체결·잔량이 같은 마켓 단위를 지키는지 확인한다. 완료 뒤 잔량 0도 허용한다. */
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
