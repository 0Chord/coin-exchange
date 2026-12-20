package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import java.util.concurrent.TimeUnit

internal const val SNAPSHOT_CHUNK_BYTES = 4_096
internal val SNAPSHOT_PROGRESS_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30)
