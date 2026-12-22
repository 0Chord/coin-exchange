package com.exchange.core.api.trading.application.model

fun requireOrderQueryText(value: String) {
    require(value.isNotBlank() && value.length <= 256 && value.none { Character.isISOControl(it) }) { "invalid query text" }
}
