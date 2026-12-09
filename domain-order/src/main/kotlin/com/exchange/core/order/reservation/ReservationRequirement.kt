package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId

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
