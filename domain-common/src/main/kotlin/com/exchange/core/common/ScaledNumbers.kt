package com.exchange.core.common

/**
 * base 자산 1단위의 가격을 quote 자산의 최소 단위로 표현한다.
 * BTC-KRW에서 `Price(50_000_000)`은 1 BTC당 5천만 원이다.
 */
@JvmInline
value class Price(
    val value: Long,
) : Comparable<Price> {
    init {
        require(value > 0) { "price must be positive" }
    }

    override fun compareTo(other: Price): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}

/**
 * base 자산의 최소 단위 개수. 소수 자릿수가 8인 BTC에서 `Quantity(10_000_000)`은 0.1 BTC다.
 * 체결 후 잔량이 0일 수 있어 이 타입은 0을 허용한다. 신규 주문에서는 수량이 양수여야 한다.
 */
@JvmInline
value class Quantity(
    val value: Long,
) : Comparable<Quantity> {
    init {
        require(value >= 0) { "quantity must be positive" }
    }

    /** 두 수량의 합이 Long 범위를 넘으면 음수가 되어 생성 시 검증에서 거절된다. */
    operator fun plus(other: Quantity): Quantity = Quantity(value + other.value)

    /** 뺄 수량이 현재 수량보다 크면 생성 시 음수 검증에서 거절된다. */
    operator fun minus(other: Quantity): Quantity = Quantity(value - other.value)

    fun isZero(): Boolean = value == 0L

    override fun compareTo(other: Quantity): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()

    companion object {
        val ZERO = Quantity(0)
    }
}

/**
 * 자산의 최소 단위로 표현한 금액. 자산 종류는 함께 전달되는 [AssetId]로 구분한다.
 * 예를 들어 원화 잔고의 `Amount(5_000_000)`은 최소 단위가 1원이면 500만 원이다.
 */
@JvmInline
value class Amount(
    val value: Long,
) : Comparable<Amount> {
    init {
        require(value >= 0) { "amount must not be negative" }
    }

    fun isZero(): Boolean = value == 0L

    override fun compareTo(other: Amount): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()

    companion object {
        val ZERO = Amount(0)
    }
}
