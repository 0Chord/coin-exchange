package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.trading.request.topology.ClusterLineage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** 인증서는 카운터 값뿐 아니라 재현 가능한 복구 집합을 식별한다. */
internal data class RemotePrefixProof(
    val lineage: ClusterLineage,
    val authorityEpoch: Long,
    val executionManifestSha256: String,
    val artifactIndexSha256: String,
    val clusterId: Int,
    val logRecordingId: Long,
    val recoverableThrough: Long,
    val snapshots: List<SnapshotProof>,
    val terms: List<RecoveryTerm>,
    val tailChainSha256: String,
    val genesisChain: Boolean = false,
    val appliedThrough: Long = recoverableThrough,
) {
    init {
        require(authorityEpoch > 0 && recoverableThrough >= 0 && logRecordingId >= 0)
        require(appliedThrough in 0..recoverableThrough && (genesisChain || appliedThrough == recoverableThrough))
        require(snapshots.size == 2 && snapshots.map { it.entry.serviceId }.toSet() == setOf(-1, 0))
        val first = snapshots.first().entry
        require(first.logPosition <= recoverableThrough)
        require(
            snapshots.all {
                it.entry.logPosition == first.logPosition && it.entry.leadershipTermId == first.leadershipTermId &&
                    it.entry.termBaseLogPosition == first.termBaseLogPosition
            },
        )
        require(terms.isNotEmpty() && terms.size <= MAX_TERMS)
        if (genesisChain) {
            require(terms.first().basePosition == 0L)
            require(terms.any { it.leadershipTermId == first.leadershipTermId && it.basePosition == first.termBaseLogPosition })
        } else {
            require(terms.first().leadershipTermId == first.leadershipTermId)
        }
        require(terms.all { it.recordingId == logRecordingId })
        require(terms.zipWithNext().all { (a, b) -> b.leadershipTermId > a.leadershipTermId && b.basePosition >= a.basePosition })
        require(terms.last().basePosition <= recoverableThrough)
        require(listOf(executionManifestSha256, artifactIndexSha256, tailChainSha256).all { it.matches(Regex("[0-9a-f]{64}")) })
        require(snapshots.all { it.streamSha256.matches(Regex("[0-9a-f]{64}")) })
    }

    fun encode(): ByteArray =
        ByteArrayOutputStream()
            .also { bytes ->
                DataOutputStream(bytes).use { out ->
                    out.writeInt(MAGIC)
                    out.writeUTF(if (genesisChain) GENESIS_FORMAT else LEGACY_FORMAT)
                    out.writeLong(lineage.high)
                    out.writeLong(lineage.low)
                    out.writeLong(authorityEpoch)
                    out.writeUTF(executionManifestSha256)
                    out.writeUTF(artifactIndexSha256)
                    out.writeInt(clusterId)
                    out.writeLong(logRecordingId)
                    out.writeLong(recoverableThrough)
                    snapshots.sortedBy { it.entry.serviceId }.forEach { (entry, hash) ->
                        out.writeLong(entry.recordingId)
                        out.writeLong(entry.leadershipTermId)
                        out.writeLong(entry.termBaseLogPosition)
                        out.writeLong(entry.logPosition)
                        out.writeLong(entry.timestamp)
                        out.writeInt(entry.serviceId)
                        out.writeInt(entry.type)
                        out.writeUTF(hash)
                    }
                    out.writeInt(terms.size)
                    for (term in terms) {
                        out.writeLong(term.recordingId)
                        out.writeLong(term.leadershipTermId)
                        out.writeLong(term.basePosition)
                        out.writeLong(term.timestamp)
                    }
                    out.writeUTF(tailChainSha256)
                    if (genesisChain) out.writeLong(appliedThrough)
                    out.writeInt(END)
                }
            }.toByteArray()
            .also { require(it.size <= RemoteRecoveryFiles.MAX_PROOF_BYTES) }

    companion object {
        private const val LEGACY_FORMAT = "aeron=1.53.3;archiveSync=2;serviceCount=1;boundedSnapshot=2"
        private const val GENESIS_FORMAT = "aeron=1.53.3;archiveSync=2;serviceCount=1;splitGenesis=1"
        private const val MAGIC = 0x52505032
        private const val END = 0x50524f46
        private const val MAX_TERMS = 16_384
        val EMPTY_TAIL_SHA256: String = RemoteRecoveryFiles.sha256("exchange-remote-tail-v1".toByteArray())

        fun decode(bytes: ByteArray): RemotePrefixProof {
            require(bytes.size in 1..RemoteRecoveryFiles.MAX_PROOF_BYTES)
            return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readInt() == MAGIC)
                val format = input.readUTF()
                require(format == LEGACY_FORMAT || format == GENESIS_FORMAT)
                val lineage = ClusterLineage(input.readLong(), input.readLong())
                val epoch = input.readLong()
                val execution = input.readUTF()
                val artifacts = input.readUTF()
                val cluster = input.readInt()
                val recording = input.readLong()
                val position = input.readLong()
                val snapshots =
                    List(2) {
                        SnapshotProof(
                            BackupRecordingEntry(
                                input.readLong(),
                                input.readLong(),
                                input.readLong(),
                                input.readLong(),
                                input.readLong(),
                                input.readInt(),
                                input.readInt(),
                            ),
                            input.readUTF(),
                        )
                    }
                val count = input.readInt()
                require(count in 1..MAX_TERMS)
                val terms = List(count) { RecoveryTerm(input.readLong(), input.readLong(), input.readLong(), input.readLong()) }
                val chain = input.readUTF()
                val isGenesis = format == GENESIS_FORMAT
                val appliedThrough = if (isGenesis) input.readLong() else position
                require(input.readInt() == END && input.read() == -1)
                RemotePrefixProof(
                    lineage = lineage,
                    authorityEpoch = epoch,
                    executionManifestSha256 = execution,
                    artifactIndexSha256 = artifacts,
                    clusterId = cluster,
                    logRecordingId = recording,
                    recoverableThrough = position,
                    snapshots = snapshots,
                    terms = terms,
                    tailChainSha256 = chain,
                    genesisChain = isGenesis,
                    appliedThrough = appliedThrough,
                )
            }
        }
    }
}
