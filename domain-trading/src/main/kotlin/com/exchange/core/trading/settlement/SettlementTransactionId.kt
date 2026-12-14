package com.exchange.core.trading.settlement

import com.exchange.core.common.MarketId
import com.exchange.core.trading.admission.tradingIdentifierSha256
import com.exchange.core.trading.admission.writeTradingIdentifierInt
import com.exchange.core.trading.admission.writeTradingIdentifierLong
import java.util.Base64

/** 구분자나 로컬 시각에 기대지 않는 v1 체결 원장 ID. 기존 64자 한도 안의 ASCII 57자다. */
internal fun settlementTransactionId(
    marketId: MarketId,
    engineSequence: Long,
): String {
    require(engineSequence > 0) { "체결 순번은 양수여야 합니다" }
    val market = marketId.value.toByteArray(Charsets.UTF_8)
    val bytes = ByteArray(4 + Int.SIZE_BYTES + market.size + Long.SIZE_BYTES)
    writeTradingIdentifierInt(bytes, 0, 0x53544C31)
    writeTradingIdentifierInt(bytes, 4, market.size)
    market.copyInto(bytes, 4 + Int.SIZE_BYTES)
    writeTradingIdentifierLong(bytes, 4 + Int.SIZE_BYTES + market.size, engineSequence)
    val digest = tradingIdentifierSha256(bytes)
    return "SETTLEMENT:v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}
