package com.exchange.core.api.trading.infrastructure.codec.result

internal enum class CompactResultFormat(
    val plainFlag: Int,
    val compressedFlag: Int,
    val gtc32: Boolean = false,
    val policy: Boolean = false,
) {
    LIMIT_GTC(10, 11),
    MARKET(12, 13),
    LIMIT_WITH_IOC(14, 15),
    LIMIT_WITH_FOK(16, 17),
    LIMIT_GTC_32(20, 21, gtc32 = true),
    POLICY_GTC(22, 23, policy = true),
    POLICY_GTC_32(24, 25, gtc32 = true, policy = true),
    ;

    val hasImmediateLimitOrders: Boolean get() = this == LIMIT_WITH_IOC || this == LIMIT_WITH_FOK

    companion object {
        fun fromFlags(flags: Int): CompactResultFormat? =
            when (flags) {
                10, 11 -> LIMIT_GTC
                12, 13 -> MARKET
                14, 15 -> LIMIT_WITH_IOC
                16, 17 -> LIMIT_WITH_FOK
                20, 21 -> LIMIT_GTC_32
                22, 23 -> POLICY_GTC
                24, 25 -> POLICY_GTC_32
                else -> null
            }
    }
}
