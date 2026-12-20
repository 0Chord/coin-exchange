package com.exchange.core.marketdata.book

internal data class PriceLevelKey(
    val side: BookSide,
    val price: Long,
)
