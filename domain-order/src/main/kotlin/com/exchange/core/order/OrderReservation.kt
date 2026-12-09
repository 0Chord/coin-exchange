package com.exchange.core.order

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.market.MarketDefinition

/**
 * 잔고에서 예약할 자산과 금액.
 *
 * @property tradeReserveAmount 지정가 매수 대금, 시장가 매수의 수수료 포함 예산 또는 매도 수량
 * @property feeReserveAmount 지정가 매수에서 대금과 별도로 예약하는 수수료
 */
data class ReservationRequirement(
    val assetId: AssetId,
    val tradeReserveAmount: Amount,
    val feeReserveAmount: Amount,
) {
    constructor(
        assetId: AssetId,
        amount: Amount,
    ) : this(
        assetId = assetId,
        tradeReserveAmount = amount,
        feeReserveAmount = Amount.ZERO,
    )

    /** 거래 예약액과 수수료 예약액의 합이 Long 범위를 넘으면 생성에 실패한다. */
    val totalReserveAmount: Amount =
        try {
            Amount(
                Math.addExact(
                    tradeReserveAmount.value,
                    feeReserveAmount.value,
                ),
            )
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException(
                "total reservation amount overflow",
                error,
            )
        }
}

enum class OrderReservationStatus {
    ACTIVE,
    SETTLED,
    RELEASED,
}

/**
 * 사용자·자산별 예약 잔고 가운데 한 주문에 묶인 금액을 추적한다.
 * [reservedAmount]와 [remainingAmount]에는 각각 최초 수수료 예약액과 남은 수수료 예약액이 포함된다.
 * 수수료는 접수 시 고정한 [feePolicySnapshot]으로 계산한다.
 *
 * @property limitPrice 시장가 주문은 null
 * @property initialQuantity 금액으로 접수하는 시장가 매수는 null
 * @property remainingQuantity 금액으로 접수하는 시장가 매수는 null
 * @property feeRemainder 다음 체결로 넘기는 최소 금액 단위 미만 수수료
 * @property releasedAmount 취소 때 반환한 금액. 예전 RELEASED 기록의 null은 반환액 미상이다.
 * @property quoteBudget 시장가 매수의 수수료 포함 총지출 한도. 다른 주문은 null이다.
 */
data class OrderReservation(
    val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val assetId: AssetId,
    val limitPrice: Price?,
    val initialQuantity: Quantity?,
    val remainingQuantity: Quantity?,
    val reservedAmount: Amount,
    val remainingAmount: Amount,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    val initialFeeReserveAmount: Amount,
    val remainingFeeReserveAmount: Amount,
    val status: OrderReservationStatus,
    val feeRemainder: FeeRemainder = FeeRemainder.ZERO,
    val releasedAmount: Amount? = null,
    val orderType: OrderType = OrderType.LIMIT,
    val quoteBudget: Amount? = null,
) {
    init {
        if (orderType == OrderType.MARKET && side == Side.BUY) {
            require(limitPrice == null && initialQuantity == null && remainingQuantity == null) {
                "market BUY has a quote budget instead of a limit price or requested quantity"
            }
            require(quoteBudget != null && quoteBudget.value > 0 && reservedAmount == quoteBudget) {
                "market BUY must reserve its complete quote budget"
            }
            require(initialFeeReserveAmount.isZero() && remainingFeeReserveAmount.isZero()) {
                "market BUY fees are consumed from its total quote budget"
            }
        } else {
            require(initialQuantity != null && initialQuantity.value > 0) { "initialQuantity must be positive" }
            require(remainingQuantity != null && remainingQuantity <= initialQuantity) {
                "remaining quantity must not exceed initial quantity"
            }
            require(quoteBudget == null) { "quantity orders cannot carry a quote budget" }
            require((orderType == OrderType.LIMIT) == (limitPrice != null)) {
                "only LIMIT orders have a limit price"
            }
        }
        require(reservedAmount.value > 0) {
            "reserved amount must be positive"
        }

        require(remainingAmount <= reservedAmount) {
            "remaining amount must not exceed reserved amount"
        }

        require(initialFeeReserveAmount <= reservedAmount) {
            "initial fee reserve must not exceed reserved amount"
        }

        require(remainingFeeReserveAmount <= initialFeeReserveAmount) {
            "remaining fee reserve must not exceed initial fee reserve"
        }

        require(remainingFeeReserveAmount <= remainingAmount) {
            "remaining fee reserve must not exceed remaining reserved amount"
        }

        require(
            releasedAmount == null ||
                (status == OrderReservationStatus.RELEASED && releasedAmount.value > 0 && releasedAmount <= reservedAmount),
        ) {
            "released amount must be positive, within reserved amount and only belong to RELEASED"
        }

        when (status) {
            OrderReservationStatus.ACTIVE -> {
                require(remainingQuantity == null || !remainingQuantity.isZero()) {
                    "active reservation must have remaining quantity"
                }

                require(!remainingAmount.isZero()) {
                    "active reservation must have remaining amount"
                }
            }

            OrderReservationStatus.SETTLED -> {
                require(remainingQuantity == null || remainingQuantity.isZero()) {
                    "settled reservation must not have remaining quantity"
                }

                require(remainingAmount.isZero()) {
                    "settled reservation must not have remaining amount"
                }
            }

            OrderReservationStatus.RELEASED -> {
                require(remainingAmount.isZero()) {
                    "released reservation must not have remaining amount"
                }
            }
        }
    }

    /** 승인 수신·복원에서 [create]와 같은 최초 예약인지 새 객체 없이 대조한다. */
    fun matchesInitial(
        marketId: MarketId,
        orderId: OrderId,
        userId: UserId,
        side: Side,
        limitPrice: Price?,
        quantity: Quantity?,
        requirement: ReservationRequirement,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): Boolean =
        this.marketId == marketId && this.orderId == orderId && this.userId == userId &&
            this.side == side && assetId == requirement.assetId && this.limitPrice == limitPrice &&
            initialQuantity == quantity && remainingQuantity == quantity &&
            reservedAmount == requirement.totalReserveAmount && remainingAmount == requirement.totalReserveAmount &&
            this.feePolicySnapshot == feePolicySnapshot && initialFeeReserveAmount == requirement.feeReserveAmount &&
            remainingFeeReserveAmount == requirement.feeReserveAmount && status == OrderReservationStatus.ACTIVE &&
            feeRemainder == FeeRemainder.ZERO && releasedAmount == null &&
            this.orderType == orderType && this.quoteBudget == quoteBudget

    /** 취소 시 반환액을 기록한 새 예약을 반환한다. 남은 수량은 취소된 수량으로 보존한다. */
    fun release(): OrderReservation {
        check(status == OrderReservationStatus.ACTIVE) {
            "only active reservation can be released"
        }

        return copy(
            remainingAmount = Amount.ZERO,
            remainingFeeReserveAmount = Amount.ZERO,
            status = OrderReservationStatus.RELEASED,
            releasedAmount = remainingAmount,
        )
    }

    /**
     * 이미 발생한 체결 수량과 예약 감소액을 반영한 새 예약을 반환한다.
     * [nextFeeRemainder]에는 이전 나머지가 이미 포함돼 있다. 생략하면 기존 나머지를 유지한다.
     */
    fun applyFill(
        filledQuantity: Quantity,
        tradeReserveAmountToReduce: Amount,
        feeReserveAmountToReduce: Amount,
        nextFeeRemainder: FeeRemainder = feeRemainder,
    ): OrderReservation {
        check(status == OrderReservationStatus.ACTIVE) {
            "only active reservation can be filled"
        }

        require(filledQuantity.value > 0) {
            "filled quantity must be positive"
        }

        val currentRemainingQuantity = requireNotNull(remainingQuantity) { "quantity fill requires a quantity order" }
        require(filledQuantity <= currentRemainingQuantity) {
            "filled quantity must not exceed remaining quantity"
        }

        require(tradeReserveAmountToReduce.value > 0) {
            "trade reserve amount to reduce must be positive"
        }

        /*
         * remainingAmount에는 거래 예약액과 수수료 예약액이 함께 들어 있다.
         * 따라서 남은 거래 예약액은 수수료 예약액을 제외한 값이다.
         */
        val remainingTradeReserveAmount =
            Amount(
                remainingAmount.value - remainingFeeReserveAmount.value,
            )

        require(tradeReserveAmountToReduce <= remainingTradeReserveAmount) {
            "trade reserve amount to reduce must not exceed remaining trade reserve"
        }

        require(feeReserveAmountToReduce <= remainingFeeReserveAmount) {
            "fee reserve amount to reduce must not exceed remaining fee reserve"
        }

        val totalReserveAmountToReduce =
            Amount(
                Math.addExact(
                    tradeReserveAmountToReduce.value,
                    feeReserveAmountToReduce.value,
                ),
            )

        val nextRemainingQuantity =
            currentRemainingQuantity - filledQuantity

        val nextRemainingAmount =
            Amount(
                remainingAmount.value - totalReserveAmountToReduce.value,
            )

        val nextRemainingFeeReserveAmount =
            Amount(
                remainingFeeReserveAmount.value -
                    feeReserveAmountToReduce.value,
            )

        val nextStatus =
            if (nextRemainingQuantity.isZero()) {
                OrderReservationStatus.SETTLED
            } else {
                OrderReservationStatus.ACTIVE
            }

        return copy(
            remainingQuantity = nextRemainingQuantity,
            remainingAmount = nextRemainingAmount,
            remainingFeeReserveAmount = nextRemainingFeeReserveAmount,
            status = nextStatus,
            feeRemainder = nextFeeRemainder,
        )
    }

    /** 시장가 매수의 실제 대금과 수수료만 총예산에서 소비한다. 종료 후 남은 예산은 별도로 반환한다. */
    fun applyMarketBuyFill(
        totalSpend: Amount,
        nextFeeRemainder: FeeRemainder,
    ): OrderReservation {
        check(status == OrderReservationStatus.ACTIVE) { "only active reservation can be filled" }
        require(orderType == OrderType.MARKET && side == Side.BUY) { "quote budget fill requires a market BUY" }
        require(totalSpend.value > 0 && totalSpend <= remainingAmount) { "market BUY spend exceeds remaining quote budget" }
        val nextRemainingAmount = Amount(remainingAmount.value - totalSpend.value)
        return copy(
            remainingAmount = nextRemainingAmount,
            status = if (nextRemainingAmount.isZero()) OrderReservationStatus.SETTLED else OrderReservationStatus.ACTIVE,
            feeRemainder = nextFeeRemainder,
        )
    }

    companion object {
        /** 계산된 [requirement]로 활성 예약을 만든다. 실제 잔고 예약은 호출부가 적용한다. */
        fun create(
            marketId: MarketId,
            orderId: OrderId,
            userId: UserId,
            side: Side,
            limitPrice: Price?,
            quantity: Quantity?,
            requirement: ReservationRequirement,
            feePolicySnapshot: TradingFeePolicySnapshot,
            orderType: OrderType = OrderType.LIMIT,
            quoteBudget: Amount? = null,
        ): OrderReservation =
            OrderReservation(
                marketId = marketId,
                orderId = orderId,
                userId = userId,
                side = side,
                assetId = requirement.assetId,
                limitPrice = limitPrice,
                initialQuantity = quantity,
                remainingQuantity = quantity,
                reservedAmount = requirement.totalReserveAmount,
                remainingAmount = requirement.totalReserveAmount,
                feePolicySnapshot = feePolicySnapshot,
                initialFeeReserveAmount = requirement.feeReserveAmount,
                remainingFeeReserveAmount = requirement.feeReserveAmount,
                status = OrderReservationStatus.ACTIVE,
                feeRemainder = FeeRemainder.ZERO,
                orderType = orderType,
                quoteBudget = quoteBudget,
            )
    }
}

class OrderReservationCalculator internal constructor(
    private val buyOrderFundingQuoteCalculator: BuyOrderFundingQuoteCalculator,
    fixtureReuseLimitRequirements: Boolean,
) {
    constructor(buyOrderFundingQuoteCalculator: BuyOrderFundingQuoteCalculator) :
        this(buyOrderFundingQuoteCalculator, java.lang.Boolean.getBoolean("exchange.benchmark.reuse-limit-reservation-requirements"))

    private val recentRequirements =
        if (fixtureReuseLimitRequirements) ThreadLocal.withInitial(::RecentLimitRequirements) else null

    private class RecentLimitRequirements {
        var buy: CachedLimitRequirement? = null
        var sell: CachedLimitRequirement? = null
    }

    private class CachedLimitRequirement(
        val market: MarketDefinition,
        val feePolicySnapshot: TradingFeePolicySnapshot,
        val price: Price,
        val quantity: Quantity,
        val requirement: ReservationRequirement,
    )

    /**
     * 지정가 매수는 대금과 수수료, 시장가 매수는 수수료를 포함한 [quoteBudget], 매도는 판매 수량을 예약한다.
     * 지정가 주문의 대금은 quote 자산의 최소 단위와 Long 범위에 맞아야 한다.
     */
    fun calculate(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): ReservationRequirement {
        if (orderType == OrderType.MARKET) return calculateMarket(market, side, price, quantity, quoteBudget)
        require(quoteBudget == null) { "LIMIT orders cannot carry a quote budget" }
        val limitPrice = requireNotNull(price) { "LIMIT price is required" }
        val requestedQuantity = requireNotNull(quantity) { "LIMIT quantity is required" }
        val recent = recentRequirements?.get()
        if (recent == null) return calculateLimit(market, side, limitPrice, requestedQuantity, feePolicySnapshot)

        val cached = if (side == Side.BUY) recent.buy else recent.sell
        if (cached != null && cached.price == limitPrice && cached.quantity == requestedQuantity &&
            cached.market == market && cached.feePolicySnapshot == feePolicySnapshot
        ) {
            return cached.requirement
        }

        val requirement = calculateLimit(market, side, limitPrice, requestedQuantity, feePolicySnapshot)
        val entry = CachedLimitRequirement(market, feePolicySnapshot, limitPrice, requestedQuantity, requirement)
        if (side == Side.BUY) recent.buy = entry else recent.sell = entry
        return requirement
    }

    private fun calculateLimit(
        market: MarketDefinition,
        side: Side,
        limitPrice: Price,
        requestedQuantity: Quantity,
        feePolicySnapshot: TradingFeePolicySnapshot,
    ): ReservationRequirement {
        require(requestedQuantity.value > 0) {
            "reservation quantity must be positive"
        }
        market.requireOrderUnits(limitPrice, requestedQuantity)

        // 매도는 수량을 예약하지만 정산할 대금도 미리 검증해야 한다.
        val quoteAmount = market.quoteAmount(limitPrice, requestedQuantity)

        return when (side) {
            Side.BUY -> {
                val fundingQuote =
                    buyOrderFundingQuoteCalculator.calculate(
                        market = market,
                        tradeBudgetAmount = quoteAmount,
                        feePolicySnapshot = feePolicySnapshot,
                    )

                ReservationRequirement(
                    assetId = fundingQuote.quoteAssetId,
                    tradeReserveAmount = fundingQuote.tradeBudgetAmount,
                    feeReserveAmount = fundingQuote.feeReserveAmount,
                )
            }

            Side.SELL -> {
                ReservationRequirement(
                    assetId = market.baseAssetId,
                    tradeReserveAmount = Amount(requestedQuantity.value),
                    feeReserveAmount = Amount.ZERO,
                )
            }
        }
    }

    private fun calculateMarket(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): ReservationRequirement {
        require(market.marketOrderProtectionBps != null) { "market orders require configured price protection" }
        require(price == null) { "market orders cannot carry a limit price" }
        return when (side) {
            Side.BUY -> {
                require(quantity == null) { "market BUY cannot carry a requested quantity" }
                val budget = requireNotNull(quoteBudget) { "market BUY quote budget is required" }
                require(budget.value > 0) { "market BUY quote budget must be positive" }
                ReservationRequirement(market.quoteAssetId, budget, Amount.ZERO)
            }

            Side.SELL -> {
                require(quoteBudget == null) { "market SELL cannot carry a quote budget" }
                val requestedQuantity = requireNotNull(quantity) { "market SELL quantity is required" }
                require(requestedQuantity.value > 0) { "market SELL quantity must be positive" }
                market.requireQuantityUnits(requestedQuantity)
                ReservationRequirement(market.baseAssetId, Amount(requestedQuantity.value), Amount.ZERO)
            }
        }
    }
}
