package com.exchange.core.api.trading.infrastructure.recovery.bundle

internal data class RetainedBundleProof(
    val executionManifestSha256: String,
    val artifactIndexSha256: String,
)
