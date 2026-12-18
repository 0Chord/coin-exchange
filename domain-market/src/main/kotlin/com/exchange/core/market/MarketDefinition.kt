package com.exchange.core.market

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity

/**
 * @property baseAssetScale base 자산 수량을 최소 단위로 표현할 때 사용하는 소수 자릿수. BTC는 8이다.
 * @property quantityStep 체결 단위. 기본값은 base 자산 1단위다.
 * @property marketOrderProtectionBps 매칭 시작 시 최우선 반대 호가 기준의 보호 비율. null이면 시장가 주문을 받지 않는다.
 * @property priceTick 고정 호가의 간격 또는 정책에서 부분 체결 대금을 정확히 표현할 수 있는 가장 작은 간격.
 * @property orderPolicy 기존 이력에 지정한 고정 정책.
 * @property entryStep 최초 주문 수량의 간격.
 * @property rules 최초 주문의 방향과 유형별로 선택한 발행 규칙.
 */
class MarketDefinition(
    val marketId: MarketId,
    val baseAssetId: AssetId,
    val quoteAssetId: AssetId,
    val baseAssetScale: Int,
    val priceTick: Long = 1,
    val quantityStep: Long = BaseAssetScale.fromDecimalPlaces(baseAssetScale).unitsPerBaseAsset,
    val marketOrderProtectionBps: Int? = null,
    val orderPolicy: OrderPolicy? = null,
    val entryStep: Long = quantityStep,
    val rules: OrderRules? = null,
) {
    private val quantityScale: BaseAssetScale
    private val bands: List<PriceTickBand>
    private val amountRange = rules?.amountRange ?: orderPolicy?.amountRange

    init {
        require(baseAssetId != quoteAssetId) {
            "base asset and quote asset must be different"
        }

        quantityScale = BaseAssetScale.fromDecimalPlaces(baseAssetScale)

        require(priceTick > 0) { "priceTick must be positive" }
        require(quantityStep > 0) { "quantityStep must be positive" }
        require(entryStep > 0 && entryStep % quantityStep == 0L) { "entryStep must be a positive multiple of quantityStep" }
        require(rules == null || orderPolicy == null) { "cannot mix legacy and published order rules" }
        require(marketOrderProtectionBps == null || marketOrderProtectionBps in 0..9_999) {
            "market order protection must be between 0 and 9999 basis points"
        }

        require(quantityScale.canRepresentQuote(priceTick, quantityStep)) {
            "priceTick and quantityStep must produce an exact quote amount"
        }
        if (orderPolicy != null) require(quoteAssetId == orderPolicy.quoteAssetId) { "order policy quote asset differs" }
        bands = rules?.exactBands(quantityScale, quantityStep, entryStep) ?: orderPolicy?.exactBands(quantityScale, quantityStep).orEmpty()
        if (bands.isNotEmpty()) {
            require(priceTick == bands.first().tick) { "priceTick must equal the first exact price increment" }
        }
    }

    fun supportsMarketOrders(): Boolean = marketOrderProtectionBps != null

    fun priceBands(): List<PriceTickBand> = bands

    fun priceTickAt(price: Price): Long {
        if (bands.isEmpty()) return priceTick
        val index = bands.binarySearch { it.fromInclusive.compareTo(price.value) }
        val bandIndex = if (index >= 0) index else -index - 2
        require(bandIndex >= 0) { "price is below the first exact price band" }
        return bands[bandIndex].tick
    }

    fun requireInitialLimit(
        price: Price,
        quantity: Quantity,
    ) {
        requireOrderUnits(price, quantity)
        requireEntryQuantity(quantity)
        if (!acceptsOrderAmount(price, quantity)) throw OrderAmountOutOfRangeException()
    }

    fun requireInitialBudget(budget: Amount) {
        if (amountRange != null && budget.value !in amountRange) throw OrderAmountOutOfRangeException()
    }

    /** [requireOrderUnits]를 통과한 가격과 수량으로 원주문 금액이 정책 한도 안에 있는지 판정한다. */
    fun acceptsOrderAmount(
        price: Price,
        quantity: Quantity,
    ): Boolean = amountRange == null || quantityScale.quoteInRange(price, quantity, amountRange)

    /** 가격과 수량의 간격을 검사한다. 남은 수량이 0인 경우도 허용한다. */
    fun requireOrderUnits(
        price: Price,
        quantity: Quantity,
    ) {
        require(price.value % priceTickAt(price) == 0L) { "order price must align with market price tick" }
        requireQuantityUnits(quantity)
    }

    fun requireEntryQuantity(quantity: Quantity) {
        require(quantity.value % entryStep == 0L) { "order quantity must align with entry step" }
    }

    fun hasSameExecutionUnits(other: MarketDefinition): Boolean =
        marketId == other.marketId && baseAssetId == other.baseAssetId && quoteAssetId == other.quoteAssetId &&
            baseAssetScale == other.baseAssetScale && quantityStep == other.quantityStep

    /** 다른 발행본에서 승인된 maker 가격도 체결 단위당 대금이 정확하면 사용할 수 있다. */
    fun requireExecutionUnits(
        price: Price,
        quantity: Quantity,
    ) {
        if (rules == null) return requireOrderUnits(price, quantity)
        requireQuantityUnits(quantity)
        quantityScale.quoteAmount(price, Quantity(quantityStep))
    }

    fun requireQuantityUnits(quantity: Quantity) {
        require(quantity.value % quantityStep == 0L) { "order quantity must align with market quantity step" }
    }

    /** quote 자산의 최소 단위로 대금을 반환한다. 가격·수량 간격은 [requireOrderUnits]에서 검사한다. */
    fun quoteAmount(
        price: Price,
        quantity: Quantity,
    ): Amount = quantityScale.quoteAmount(price, quantity)

    /** 기존 설정에서 체결 단위만 복사해 바꾸면 기본 입력 단위도 함께 바뀐다. */
    fun copy(
        marketId: MarketId = this.marketId,
        baseAssetId: AssetId = this.baseAssetId,
        quoteAssetId: AssetId = this.quoteAssetId,
        baseAssetScale: Int = this.baseAssetScale,
        priceTick: Long = this.priceTick,
        quantityStep: Long = this.quantityStep,
        marketOrderProtectionBps: Int? = this.marketOrderProtectionBps,
        orderPolicy: OrderPolicy? = this.orderPolicy,
        entryStep: Long = if (this.entryStep == this.quantityStep) quantityStep else this.entryStep,
        rules: OrderRules? = this.rules,
    ) = MarketDefinition(
        marketId,
        baseAssetId,
        quoteAssetId,
        baseAssetScale,
        priceTick,
        quantityStep,
        marketOrderProtectionBps,
        orderPolicy,
        entryStep,
        rules,
    )

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is MarketDefinition && hasSameExecutionUnits(other) && priceTick == other.priceTick &&
                    marketOrderProtectionBps == other.marketOrderProtectionBps && orderPolicy == other.orderPolicy &&
                    entryStep == other.entryStep && rules == other.rules
            )

    override fun hashCode(): Int =
        java.util.Objects.hash(
            marketId,
            baseAssetId,
            quoteAssetId,
            baseAssetScale,
            priceTick,
            quantityStep,
            marketOrderProtectionBps,
            orderPolicy,
            entryStep,
            rules,
        )
}
