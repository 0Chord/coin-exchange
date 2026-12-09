package com.exchange.core.fee

/** 백만분율 정수로 표현한 수수료율. `FeeRate(10_000)`은 1%다. */
@JvmInline
value class FeeRate(
    val partsPerMillion: Long,
) : Comparable<FeeRate> {
    init {
        require(partsPerMillion in 0..DENOMINATOR) {
            "fee rate must be between 0% and 100%"
        }
    }

    override fun compareTo(other: FeeRate): Int = partsPerMillion.compareTo(other.partsPerMillion)

    companion object {
        const val DENOMINATOR: Long = 1_000_000

        val ZERO = FeeRate(0)
    }
}
