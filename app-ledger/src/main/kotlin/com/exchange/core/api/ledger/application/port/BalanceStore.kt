package com.exchange.core.api.ledger.application.port

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance

/**
 * 잔고 조건 검사와 변경을 원자적으로 수행하고 변경 직후의 잔고를 반환한다.
 * 잔고 행이 없으면 [BalanceNotFoundException]으로 금액 부족과 구분한다.
 */
interface BalanceStore {
    fun reserve(
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): Balance

    fun release(
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): Balance

    fun consumeHold(
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): Balance

    fun credit(
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): Balance
}
