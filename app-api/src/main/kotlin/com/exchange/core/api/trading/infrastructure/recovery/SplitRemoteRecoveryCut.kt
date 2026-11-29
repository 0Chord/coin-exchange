package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.aeron.RecordedApplicationFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal data class SplitRemoteRecoveryProgress(
    val admissions: Long = 0,
    val results: Long = 0,
    val settlements: Long = 0,
    val ledger: Long = 0,
) {
    init {
        require(admissions >= 0 && results >= 0 && settlements in 0..results && ledger >= 0)
    }
}

/** 두 위치는 서로 다른 Archive에 속한다. 함께 복원 가능한 범위만 한 번에 공개한다. */
internal data class SplitRemoteRecoveryCut(
    val authorityEpoch: Long,
    val market: String,
    val funds: RemotePrefixProof,
    val matching: RemotePrefixProof,
    val admissionsOpen: Boolean = true,
    val fundsRunId: String,
    val matchingRunId: String,
    val fundsOrigin: String,
    val matchingOrigin: String,
    val authorityId: String,
    val progress: SplitRemoteRecoveryProgress = SplitRemoteRecoveryProgress(),
) {
    init {
        require(authorityEpoch > 0 && funds.authorityEpoch == authorityEpoch && matching.authorityEpoch == authorityEpoch)
        require(market.isNotBlank() && market.length <= 128)
        require(funds.lineage != matching.lineage && funds.clusterId != matching.clusterId)
        require(funds.genesisChain && matching.genesisChain)
        require(RUN_ID.matches(fundsRunId) && RUN_ID.matches(matchingRunId))
        require(listOf(fundsOrigin, matchingOrigin, authorityId).all(SHA256::matches))
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(FORMAT)
            out.writeLong(authorityEpoch)
            out.writeUTF(market)
            out.writeBoolean(admissionsOpen)
            out.writeUTF(fundsRunId)
            out.writeUTF(matchingRunId)
            out.writeUTF(fundsOrigin)
            out.writeUTF(matchingOrigin)
            out.writeUTF(authorityId)
            out.writeLong(progress.admissions)
            out.writeLong(progress.results)
            out.writeLong(progress.settlements)
            out.writeLong(progress.ledger)
            for (proof in listOf(funds, matching)) {
                val encoded = proof.encode()
                out.writeInt(encoded.size)
                out.write(encoded)
            }
        }
        val body = bytes.toByteArray()
        val checksum = RemoteRecoveryFiles.sha256(body).toByteArray(Charsets.US_ASCII)
        return body + checksum
    }

    companion object {
        private const val FORMAT = 0x53524331
        private const val CHECKSUM_BYTES = 64
        private val RUN_ID = Regex("[a-z0-9-]{1,64}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        internal const val MAX_BYTES = 2 * RemoteRecoveryFiles.MAX_PROOF_BYTES + 1024

        fun decode(bytes: ByteArray): SplitRemoteRecoveryCut {
            require(bytes.size in (CHECKSUM_BYTES + 1)..MAX_BYTES)
            val body = bytes.copyOf(bytes.size - CHECKSUM_BYTES)
            val checksum = String(bytes, body.size, CHECKSUM_BYTES, Charsets.US_ASCII)
            require(checksum == RemoteRecoveryFiles.sha256(body)) { "외부 복구 위치 파일의 지문이 일치하지 않습니다" }
            return DataInputStream(ByteArrayInputStream(body)).use { input ->
                require(input.readInt() == FORMAT)
                val epoch = input.readLong()
                val market = input.readUTF()
                val admissionsOpen = input.readBoolean()
                val fundsRunId = input.readUTF()
                val matchingRunId = input.readUTF()
                val fundsOrigin = input.readUTF()
                val matchingOrigin = input.readUTF()
                val authorityId = input.readUTF()
                val progress = SplitRemoteRecoveryProgress(input.readLong(), input.readLong(), input.readLong(), input.readLong())
                val funds = readPrefix(input)
                val matching = readPrefix(input)
                require(input.read() == -1)
                SplitRemoteRecoveryCut(
                    epoch,
                    market,
                    funds,
                    matching,
                    admissionsOpen,
                    fundsRunId,
                    matchingRunId,
                    fundsOrigin,
                    matchingOrigin,
                    authorityId,
                    progress,
                )
            }
        }

        private fun readPrefix(input: DataInputStream): RemotePrefixProof {
            val size = input.readInt()
            require(size in 1..RemoteRecoveryFiles.MAX_PROOF_BYTES)
            val bytes = ByteArray(size)
            input.readFully(bytes)
            return RemotePrefixProof.decode(bytes)
        }
    }
}

internal object SplitRemoteRecoveryFiles {
    const val FILE_NAME = "split-recovery-cut.bin"
    const val LOCK_NAME = "split-recovery.lock"
    const val CLAIM_NAME = "split-promotion.claim"

    fun read(root: Path): SplitRemoteRecoveryCut {
        val path = root.resolve(FILE_NAME)
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "외부 복구 위치가 없습니다" }
        val bytes =
            Files.newInputStream(path).use { input ->
                input.readNBytes(SplitRemoteRecoveryCut.MAX_BYTES + 1)
            }
        return SplitRemoteRecoveryCut.decode(bytes)
    }

    fun publish(
        root: Path,
        cut: SplitRemoteRecoveryCut,
    ) {
        RemoteRecoveryFiles.writeForced(root.resolve(FILE_NAME), cut.encode(), SplitRemoteRecoveryCut.MAX_BYTES)
    }
}

/** 설정에 적힌 출처가 아니라 실제로 복사·재생한 첫 업무 프레임에 두 실행을 결속한다. */
internal fun splitRecoveryOrigin(frame: RecordedApplicationFrame): String {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        output.writeLong(frame.position)
        output.writeLong(frame.timestamp)
        output.writeLong(frame.clusterSessionId)
        output.write(frame.bytes)
    }
    return RemoteRecoveryFiles.sha256(bytes.toByteArray())
}
