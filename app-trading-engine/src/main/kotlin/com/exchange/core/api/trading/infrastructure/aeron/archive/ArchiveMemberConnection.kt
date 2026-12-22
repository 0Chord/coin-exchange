package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.Aeron
import org.agrona.concurrent.status.CountersReader
import java.util.concurrent.atomic.AtomicBoolean

internal class ArchiveMemberConnection(
    val member: SplitArchiveMember,
) {
    var failed = AtomicBoolean()
    var aeron: Aeron? = null
    var retryAt = 0L
    var appliedCounterId = CountersReader.NULL_COUNTER_ID
    var appliedCounterRegistration = Aeron.NULL_VALUE.toLong()
}
