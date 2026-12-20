package com.exchange.core.api.trading.infrastructure.aeron.archive

internal class ArchiveReplayWindow(
    val identity: ReplayIdentity,
    val from: Long,
    val bound: Long,
    val transferThrough: Long,
    val recheckBoundary: Boolean,
) {
    fun requiresOverlap(
        previous: ArchiveFrontier,
        leader: ArchiveLeader,
        reopened: Boolean,
        reuse: Boolean,
    ): Boolean =
        reopened || recheckBoundary || !previous.continuesOn(leader) ||
            previous.identity.recordingId != identity.recordingId ||
            (reuse && previous.identity != identity)
}
