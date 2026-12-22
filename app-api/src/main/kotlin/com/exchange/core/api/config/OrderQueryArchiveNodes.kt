package com.exchange.core.api.config

import com.exchange.core.api.trading.infrastructure.aeron.archive.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveReplayReuseMetrics
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.trading.request.topology.ClusterLineage
import io.aeron.cluster.ClusterMember

internal data class OrderQueryArchiveNodes(
    val funds: List<SplitTradingNodeSettings>,
    val matching: List<SplitTradingNodeSettings>,
) {
    fun openFundsSource(replayReuse: ArchiveReplayReuseMetrics? = null): AeronSplitArchiveSource =
        archiveSource(funds, replayReuse = replayReuse)

    val matchingByLineage = matching.groupBy { it.configuration.matchingLineage }

    fun openMatchingSource(
        lineage: ClusterLineage,
        protectedThrough: (() -> Long?)? = null,
    ): AeronSplitArchiveSource = archiveSource(matchingByLineage.getValue(lineage), protectedThrough)

    private fun archiveSource(
        nodes: List<SplitTradingNodeSettings>,
        protectedThrough: (() -> Long?)? = null,
        replayReuse: ArchiveReplayReuseMetrics? = null,
    ): AeronSplitArchiveSource {
        val first = nodes.first()
        require(nodes.all { it.clusterId == first.clusterId && it.transport.members == first.transport.members })
        val memberIds = ClusterMember.parse(first.transport.members).map { it.id() }.toSet()
        require(nodes.size == memberIds.size && nodes.map { it.transport.memberId }.toSet() == memberIds) { "Archive 읽기에는 모든 멤버가 필요합니다" }
        val members =
            nodes.map { node ->
                val transport = node.transport
                SplitArchiveMember(transport.memberId, transport.driverDirectory, transport.clusterDirectory)
            }
        return AeronSplitArchiveSource(
            members,
            first.clusterId,
            first.configuration.resultTopologySha256,
            protectedThrough = protectedThrough,
            replayReuse = replayReuse,
        )
    }
}
