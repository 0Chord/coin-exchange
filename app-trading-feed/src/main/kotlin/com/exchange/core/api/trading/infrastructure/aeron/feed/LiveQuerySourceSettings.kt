package com.exchange.core.api.trading.infrastructure.aeron.feed

import java.nio.file.Path

data class LiveQuerySourceSettings(
    val runRoot: Path,
    val ingressEndpoints: String,
    val egressEndpoint: String,
    val resultTimeoutMs: Long,
)
