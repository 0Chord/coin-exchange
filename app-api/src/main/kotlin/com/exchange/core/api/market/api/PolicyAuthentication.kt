package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.PolicyOperator
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.util.HexFormat

class PolicyAuthentication(
    configuration: String,
) {
    private val credentials: List<Pair<ByteArray, PolicyOperator>>

    init {
        val names = mutableSetOf<String>()
        val hashes = mutableSetOf<String>()
        val supported = setOf("READ", "EDIT", "APPROVE", "DEPLOY", "MEMBERS")
        credentials =
            configuration.split(",").map { entry ->
                val parts = entry.split(":")
                require(parts.size == 3)
                val (name, digest, permissions) = parts
                require(name.matches(Regex("[A-Za-z0-9._-]{1,64}")) && names.add(name))
                require(digest.matches(Regex("[0-9a-f]{64}")) && hashes.add(digest))
                val roles = permissions.split("+").toSet()
                require(supported.containsAll(roles))
                HexFormat.of().parseHex(digest) to PolicyOperator(name, roles)
            }
    }

    fun authenticate(request: HttpServletRequest): PolicyOperator {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ")) unauthorized()
        val token = header.substring(7)
        if (token.isBlank() || token.length > 1024) unauthorized()
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
        return credentials.singleOrNull { MessageDigest.isEqual(it.first, digest) }?.second ?: unauthorized()
    }

    private fun unauthorized(): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
}
