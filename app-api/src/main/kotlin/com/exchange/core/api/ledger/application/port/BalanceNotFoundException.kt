package com.exchange.core.api.ledger.application.port

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 잔고 행이 없으면 금액 부족과 구분해 처리한다. */
class BalanceNotFoundException(
    val userId: UserId,
    val assetId: AssetId,
) : IllegalStateException(
        "balance not found: " +
            "userId=${userId.value}, " +
            "assetId=${assetId.value}",
    )
