package com.exchange.core.api.trading.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.util.HexFormat

internal class TradingUserAuthentication(
    environment: Environment,
) {
    private val tokens = environment.getProperty("exchange.policy-users.tokens").orEmpty()
    val required =
        tokens.isNotBlank() ||
            environment.getProperty("exchange.policy-admin.enabled", Boolean::class.java, false) ||
            environment.getProperty("exchange.policy-publication.enabled", Boolean::class.java, false) ||
            !environment.getProperty("TRADING_POLICY_PUBLIC_KEY").isNullOrBlank()

    private val credentials =
        tokens
            .split(',')
            .filter(String::isNotBlank)
            .map {
                val user = it.substringBefore(':')
                val digest = it.substringAfter(':', "")
                require(user.isNotBlank() && user.encodeToByteArray().size <= 256 && digest.matches(Regex("[0-9a-f]{64}")))
                user to HexFormat.of().parseHex(digest)
            }.also { keys ->
                require(keys.distinctBy { it.first }.size == keys.size)
                require(keys.distinctBy { HexFormat.of().formatHex(it.second) }.size == keys.size)
            }

    fun owner(request: HttpServletRequest): String {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ") || header.length !in 8..1_031) unauthorized()
        val token = header.substring(7)
        if (token.any(Char::isWhitespace)) unauthorized()
        val digest = MessageDigest.getInstance("SHA-256").digest(token.encodeToByteArray())
        return credentials.singleOrNull { MessageDigest.isEqual(it.second, digest) }?.first ?: unauthorized()
    }

    fun requireOwner(
        request: HttpServletRequest,
        userId: String,
    ) {
        if (required && owner(request) != userId) throw ResponseStatusException(HttpStatus.FORBIDDEN)
    }

    private fun unauthorized(): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
}
