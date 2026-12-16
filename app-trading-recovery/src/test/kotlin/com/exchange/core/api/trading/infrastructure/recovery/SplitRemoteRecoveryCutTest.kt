package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRecoverySequence
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.trading.request.topology.ClusterLineage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SplitRemoteRecoveryCutTest {
    @Test fun `두 역할의 증명을 함께 복원하고 손상이나 다른 세대를 거절한다`(
        @TempDir root: Path,
    ) {
        val funds = proof(ClusterLineage(17, 1), clusterId = 97, through = 640)
        val matching = proof(ClusterLineage(17, 2), clusterId = 98, through = 384)
        val cut =
            SplitRemoteRecoveryCut(
                1,
                "BTC-USDT",
                funds,
                matching,
                admissionsOpen = false,
                fundsRunId = "funds",
                matchingRunId = "matching",
                fundsOrigin = "1".repeat(64),
                matchingOrigin = "2".repeat(64),
                authorityId = "3".repeat(64),
            )
        SplitRemoteRecoveryFiles.publish(root, cut)
        assertEquals(cut, SplitRemoteRecoveryFiles.read(root))

        assertFailsWith<IllegalArgumentException> { cut.copy(matching = matching.copy(authorityEpoch = 2)) }
        val file = root.resolve(SplitRemoteRecoveryFiles.FILE_NAME)
        val damaged = Files.readAllBytes(file)
        damaged[0] = 0
        Files.write(file, damaged)
        assertFailsWith<IllegalArgumentException> { SplitRemoteRecoveryFiles.read(root) }
    }

    @Test fun `업무 적용이 먼저 도착해도 같은 원본이 따라올 때까지 순번을 대조한다`() {
        val sequence = SplitRecoverySequence()
        sequence.consume(1, "first")
        assertEquals(0, sequence.issued)
        assertEquals(1, sequence.consumed)
        assertFailsWith<IllegalArgumentException> { sequence.issue(1, "different") }
        sequence.issue(1, "first")
        sequence.issue(2, "second")
        assertFailsWith<IllegalArgumentException> { sequence.consume(3, "third") }
        sequence.consume(2, "second")
        assertEquals(sequence.issued, sequence.consumed)
    }

    private fun proof(
        lineage: ClusterLineage,
        clusterId: Int,
        through: Long,
    ): RemotePrefixProof =
        RemotePrefixProof
            .decode(remoteTestProof(lineage, 1, through, "a".repeat(64)))
            .copy(clusterId = clusterId, genesisChain = true)
}
