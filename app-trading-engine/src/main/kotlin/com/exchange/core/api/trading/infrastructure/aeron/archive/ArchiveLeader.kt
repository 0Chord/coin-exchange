package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.Aeron

internal data class ArchiveLeader(
    val connection: ArchiveMemberConnection,
    val aeron: Aeron,
    val term: Long,
    val applied: Long,
    val committed: Long,
) {
    val position: Long get() = minOf(applied, committed)
}
