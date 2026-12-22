package com.exchange.core.marketdata.book

import com.exchange.core.common.Price

data class BookLevelChange(
    val side: BookSide,
    val price: Price,
    val quantityDelta: Long,
)
