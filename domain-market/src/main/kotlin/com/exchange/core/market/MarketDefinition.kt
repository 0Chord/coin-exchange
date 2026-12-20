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
 * @property entryStep 최초 주문 수량의 간격.
 * @property rules 이 주문에 적용하는 호가 구간과 금액 한도.
 */
class MarketDefinition(
    val marketId: MarketId,
    val baseAssetId: AssetId,
    val quoteAssetId: AssetId,
    val baseAssetScale: Int,
    val priceTick: Long = DEFAULT_PRICE_TICK,
    val quantityStep: Long = defaultQuantityStep(baseAssetScale),
    val marketOrderProtectionBps: Int? = null,
    val rules: OrderRules = OrderRules.fixed(priceTick),
    val entryStep: Long = quantityStep,
) {
    private val quantityScale: BaseAssetScale
    private val priceTickTable: PriceTickTable
    private val amountRange = rules.amountRange.takeUnless { rules.isFixed }

    init {
        require(baseAssetId != quoteAssetId) {
            "base asset and quote asset must be different"
        }

        quantityScale = BaseAssetScale.fromDecimalPlaces(baseAssetScale)

        require(priceTick > 0) { "priceTick must be positive" }
        require(quantityStep > 0) { "quantityStep must be positive" }
        require(entryStep > 0 && entryStep % quantityStep == 0L) { "entryStep must be a positive multiple of quantityStep" }
        require(!rules.isFixed || rules.bands.single().tick == priceTick) { "fixed price tick differs" }
        require(rules.initial == null || rules.initial.assetId == quoteAssetId) { "order rules quote asset differs" }
        require(marketOrderProtectionBps == null || marketOrderProtectionBps in 0..9_999) {
            "market order protection must be between 0 and 9999 basis points"
        }

        require(quantityScale.canRepresentQuote(priceTick, quantityStep)) {
            "priceTick and quantityStep must produce an exact quote amount"
        }
        priceTickTable = PriceTickTable(priceTick, rules.exactBands(quantityScale, quantityStep, entryStep))
    }

    fun supportsMarketOrders(): Boolean = marketOrderProtectionBps != null

    /** 최소 체결 수량의 대금을 정확히 계산할 수 있는 구간만 반환한다. 고정 호가 마켓은 빈 목록을 반환한다. */
    fun priceBands(): List<PriceTickBand> = priceTickTable.bands

    /**
     * 구간 시작가부터 새 호가 간격을 적용한다. 첫 구간보다 낮은 가격은 거절한다.
     * 가격이 간격의 배수인지는 [requireOrderUnits]에서 검사한다.
     */
    fun priceTickAt(price: Price): Long = priceTickTable.tickAt(price)

    /** 지정가 주문의 입력 간격과 금액 한도는 원주문 수량으로 검사한다. 부분 체결 후 잔량에는 두 조건을 다시 적용하지 않는다. */
    fun requireInitialLimit(
        price: Price,
        quantity: Quantity,
    ) {
        requireOrderUnits(price, quantity)
        requireEntryQuantity(quantity)
        if (!acceptsOrderAmount(price, quantity)) throw OrderAmountOutOfRangeException()
    }

    /** 주문 한도 안에서 입력 가능한 가격 하나를 반환한다. 구간 시작가에서는 최소 금액을 맞출 수 없을 수도 있다. */
    fun admissibleLimitPrice(): Price = rules.admissibleLimitPrice(quantityScale, quantityStep, entryStep)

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
        if (!rules.isPublished) return requireOrderUnits(price, quantity)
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
        rules: OrderRules = if (this.rules.isFixed && priceTick != this.priceTick) OrderRules.fixed(priceTick) else this.rules,
        entryStep: Long = if (this.entryStep == this.quantityStep) quantityStep else this.entryStep,
    ) = MarketDefinition(
        marketId,
        baseAssetId,
        quoteAssetId,
        baseAssetScale,
        priceTick,
        quantityStep,
        marketOrderProtectionBps,
        rules,
        entryStep,
    )

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is MarketDefinition && hasSameExecutionUnits(other) && priceTick == other.priceTick &&
                    marketOrderProtectionBps == other.marketOrderProtectionBps &&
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
            entryStep,
            rules,
        )

    companion object {
        const val DEFAULT_PRICE_TICK = 1L

        fun defaultQuantityStep(baseAssetScale: Int): Long = BaseAssetScale.fromDecimalPlaces(baseAssetScale).unitsPerBaseAsset
    }
}
