package com.exchange.core.trading.request

internal const val MAX_TRADING_TEXT_BYTES = 256

/** UTF-8 크기를 임시 바이트 배열 없이 구하며 잘못된 서로게이트/공백 식별자는 거절한다. */
internal fun tradingTextBytes(text: String): Int {
    require(text.isNotBlank()) { "invalid trading text" }
    for (index in text.indices) {
        if (text[index].code !in 1..127) return utf8Length(text, index)
    }
    return text.length
}

private fun utf8Length(
    text: String,
    start: Int,
): Int {
    require('\u0000' !in text) { "invalid trading text" }
    var bytes = text.length
    var index = start
    while (index < text.length) {
        val character = text[index++]
        if (character.code < 0x80) continue
        val extraBytes =
            when {
                character.code < 0x800 -> {
                    1
                }

                Character.isHighSurrogate(character) -> {
                    require(index < text.length && Character.isLowSurrogate(text[index])) { "invalid trading text surrogate" }
                    index++
                    2
                }

                Character.isLowSurrogate(character) -> {
                    throw IllegalArgumentException("invalid trading text surrogate")
                }

                else -> {
                    2
                }
            }
        bytes = Math.addExact(bytes, extraBytes)
    }
    return bytes
}
