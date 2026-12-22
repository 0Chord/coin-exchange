package com.exchange.core.fee

/**
 * 다음 체결로 이월할 수수료를 `numerator / FeeRate.DENOMINATOR` 최소 금액 단위로 표현한다.
 * 최소 단위가 1원이면 `FeeRemainder(510_000)`은 0.51원이다.
 */
@JvmInline
value class FeeRemainder(
    val numerator: Long,
) {
    init {
        require(
            numerator >= 0 && numerator < FeeRate.DENOMINATOR,
        ) {
            "fee remainder numerator must be non-negative and less than the denominator"
        }
    }

    companion object {
        val ZERO = FeeRemainder(0)
    }
}
