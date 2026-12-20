package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_ARCHIVE_APPLIED_TYPE_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.splitArchiveAppliedLabel
import io.aeron.Aeron
import io.aeron.AeronCounters
import io.aeron.CncFileDescriptor
import io.aeron.cluster.ElectionState
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusterCounters
import org.agrona.concurrent.status.CountersReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class ArchiveLeaderSelector(
    members: List<SplitArchiveMember>,
    private val clusterId: Int,
    private val topologySha256: String,
    private val timeoutMs: Long,
    private val onDisconnect: (Aeron) -> Unit,
) : AutoCloseable {
    private val connections = members.map(::ArchiveMemberConnection)

    fun selectLeader(): ArchiveLeader {
        val leaders = connections.mapNotNull(::findLeader)
        if (leaders.size != 1) throw SplitArchiveLeaderUnavailableException()
        return leaders.single()
    }

    fun findLeader(connection: ArchiveMemberConnection): ArchiveLeader? {
        val aeron = aeron(connection) ?: return null
        val reader = aeron.countersReader()

        fun value(type: Int): Long? {
            val id = ClusterCounters.find(reader, type, clusterId)
            return if (id == CountersReader.NULL_COUNTER_ID) null else reader.getCounterValue(id)
        }

        if (value(AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID) !=
            Cluster.Role.LEADER
                .code()
                .toLong() ||
            value(AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID) != ElectionState.CLOSED.code().toLong()
        ) {
            return null
        }
        val term = value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID) ?: return null
        val committed = value(AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID) ?: return null
        val appliedCounterId = appliedCounterId(connection, reader)
        if (appliedCounterId == CountersReader.NULL_COUNTER_ID) return null
        val applied = reader.getCounterValue(appliedCounterId)
        if (minOf(term, committed, applied) < 0L || value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID) != term ||
            value(AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID) != ElectionState.CLOSED.code().toLong() ||
            value(AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID) !=
            Cluster.Role.LEADER
                .code()
                .toLong()
        ) {
            return null
        }
        return ArchiveLeader(connection, aeron, term, applied, committed)
    }

    private fun appliedCounterId(
        connection: ArchiveMemberConnection,
        reader: CountersReader,
    ): Int {
        val cached = connection.appliedCounterId
        if (cached != CountersReader.NULL_COUNTER_ID && reader.getCounterState(cached) == CountersReader.RECORD_ALLOCATED &&
            reader.getCounterTypeId(cached) == SPLIT_ARCHIVE_APPLIED_TYPE_ID &&
            reader.getCounterRegistrationId(cached) == connection.appliedCounterRegistration
        ) {
            return cached
        }
        val appliedLabel = splitArchiveAppliedLabel(clusterId, connection.member.memberId, topologySha256)
        var appliedCounterId = CountersReader.NULL_COUNTER_ID
        reader.forEach { id, typeId, _, label ->
            if (typeId == SPLIT_ARCHIVE_APPLIED_TYPE_ID && label == appliedLabel) {
                check(appliedCounterId == CountersReader.NULL_COUNTER_ID) { "Archive 적용 위치 counter가 여러 개입니다" }
                appliedCounterId = id
            }
        }
        connection.appliedCounterId = appliedCounterId
        if (appliedCounterId != CountersReader.NULL_COUNTER_ID) {
            connection.appliedCounterRegistration = reader.getCounterRegistrationId(appliedCounterId)
        }
        return appliedCounterId
    }

    private fun aeron(connection: ArchiveMemberConnection): Aeron? {
        connection.aeron?.let { existing ->
            if (!existing.isClosed && !connection.failed.get()) return existing
            closeConnection(connection)
        }
        val now = System.nanoTime()
        if (now - connection.retryAt < 0L) return null
        if (!Files.isRegularFile(Path.of(connection.member.driverDirectory).resolve(CncFileDescriptor.CNC_FILE))) return null
        connection.retryAt = now + TimeUnit.MILLISECONDS.toNanos(250)
        val failed = AtomicBoolean()
        connection.failed = failed
        return try {
            Aeron
                .connect(
                    Aeron
                        .Context()
                        .aeronDirectoryName(connection.member.driverDirectory)
                        .driverTimeoutMs(minOf(timeoutMs, 1_000))
                        .errorHandler { failed.set(true) },
                ).also { connection.aeron = it }
        } catch (_: Exception) {
            null
        }
    }

    fun closeConnection(connection: ArchiveMemberConnection) {
        val existing = connection.aeron
        connection.aeron = null
        connection.appliedCounterId = CountersReader.NULL_COUNTER_ID
        connection.appliedCounterRegistration = Aeron.NULL_VALUE.toLong()
        existing?.use(onDisconnect)
    }

    override fun close() {
        connections.forEach { it.aeron?.close() }
    }
}
