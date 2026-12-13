package com.exchange.core.ledger.balance

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 반환하거나 체결에 쓸 금액이 동결 잔고를 초과했다. */
class InsufficientHoldException(
    val userId: UserId,
    val assetId: AssetId,
    val hold: Amount,
    val requested: Amount,
) : IllegalStateException(
        "insufficient hold: " +
            "userId=${userId.value}, " +
            "assetId=${assetId.value}, " +
            "hold=${hold.value}, " +
            "requested=${requested.value}",
    )
