package com.exchange.core.order

import com.exchange.core.common.AssetId
import com.exchange.core.common.Price
import com.exchange.core.market.MarketDefinition

/** [BUY]는 quote 자산으로 base 자산을 사고, [SELL]은 base 자산을 팔아 quote 자산을 받는다. */
enum class Side {
    BUY,
    SELL,
    ;

    fun reservationAsset(market: MarketDefinition): AssetId =
        when (this) {
            BUY -> market.quoteAssetId
            SELL -> market.baseAssetId
        }

    fun settlementCreditAsset(market: MarketDefinition): AssetId =
        when (this) {
            BUY -> market.baseAssetId
            SELL -> market.quoteAssetId
        }

    fun allowsExecutionPrice(
        limitPrice: Price,
        executionPrice: Price,
    ): Boolean =
        when (this) {
            BUY -> executionPrice <= limitPrice
            SELL -> executionPrice >= limitPrice
        }
}

enum class OrderType {
    /** 지정가보다 불리한 가격에서는 체결하지 않는다. */
    LIMIT,

    /** 가격 지정 없이 마켓의 가격 보호 범위 안에서 반대 호가와 체결한다. */
    MARKET,
}

/** 체결되지 않은 잔량의 처리 방식. */
enum class TimeInForce {
    /** 잔량을 주문장에 남긴다. */
    GTC,

    /** 즉시 체결 가능한 수량을 처리하고 잔량을 취소한다. */
    IOC,

    /** 즉시 전량을 체결할 수 있을 때만 체결한다. */
    FOK,

    /** 만료 시각 전까지 잔량을 주문장에 남긴다. */
    GTD,
}

enum class OrderReservationStatus {
    ACTIVE,
    SETTLED,
    RELEASED,
}
