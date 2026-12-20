package com.exchange.core.api.trading.infrastructure.aeron.feed.ledger

import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame

/** The test cache may narrow a verified Archive read and provide bytes for its exact frames. */
interface PreencodedArchiveLedger : AutoCloseable {
    val prefetchAtFiniteHead: Boolean get() = false

    fun availableThrough(afterPosition: Long): Long

    fun frame(input: RecordedApplicationFrame): PreencodedLedgerPublicationFrame?

    fun archiveRead(
        afterPosition: Long,
        read: SplitArchiveRead,
    )

    fun checkUsable()

    fun disable()
}
