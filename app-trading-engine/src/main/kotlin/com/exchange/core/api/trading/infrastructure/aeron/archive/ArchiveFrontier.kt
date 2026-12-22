package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.Aeron

internal data class ArchiveFrontier(
    val identity: ReplayIdentity,
    val aeron: Aeron,
    val boundary: ArchiveFrameBoundary,
) {
    fun continuesOn(leader: ArchiveLeader): Boolean =
        identity.memberId == leader.connection.member.memberId && identity.term == leader.term && aeron === leader.aeron
}
