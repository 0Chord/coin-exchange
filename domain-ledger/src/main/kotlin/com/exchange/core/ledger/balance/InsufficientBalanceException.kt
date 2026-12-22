package com.exchange.core.ledger.balance

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 예약하려는 금액이 사용 가능 잔고를 초과했다. */
class InsufficientBalanceException(
    val userId: UserId,
    val assetId: AssetId,
    val available: Amount,
    val requested: Amount,
) : IllegalStateException(
        "insufficient balance: " +
            "userId=${userId.value}, " +
            "assetId=${assetId.value}, " +
            "available=${available.value}, " +
            "requested=${requested.value}",
    )
