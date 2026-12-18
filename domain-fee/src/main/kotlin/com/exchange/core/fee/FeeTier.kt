package com.exchange.core.fee

/** 발행본에서 부여한 불변 등급 코드. 구형 포맷은 [valueOf]로 최초 네 코드만 받는다. */
@JvmInline
value class FeeTier private constructor(
    val name: String,
) {
    override fun toString(): String = name

    companion object {
        val NORMAL = FeeTier("NORMAL")
        val VIP = FeeTier("VIP")
        val VVIP = FeeTier("VVIP")
        val VVVIP = FeeTier("VVVIP")
        val entries: List<FeeTier> = java.util.List.of(NORMAL, VIP, VVIP, VVVIP)

        private val code = Regex("[A-Z][A-Z0-9_]{0,63}")

        fun of(name: String): FeeTier {
            require(code.matches(name)) { "invalid fee tier code" }
            return FeeTier(name)
        }

        fun valueOf(name: String): FeeTier = requireNotNull(entries.find { it.name == name }) { "unknown legacy fee tier" }
    }
}
