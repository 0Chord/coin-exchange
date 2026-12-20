package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.trading.request.topology.ClusterLineage
import java.nio.file.Path
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 개발용 전송 경로다. 독립 소유 백업 볼륨을 여기에 읽기 전용으로 마운트한다.
 * 운영 배포에서는 같은 gate 인터페이스에 인증된 전송 경로를 제공해야 한다.
 */
class FileRecoveryDurabilityGate(
    private val certificateRoot: Path,
    expectedLineage: ClusterLineage,
    authorityEpoch: Long,
    executionManifestSha256: String,
    maxPending: Int = 4_096,
    timeoutMs: Long = 5_000,
    pollIntervalMs: Long = 5,
) : RecoveryDurabilityGate,
    AutoCloseable {
    private val gate = BoundedRecoveryDurabilityGate(expectedLineage, authorityEpoch, executionManifestSha256, maxPending, timeoutMs)
    private val reader =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "remote-recovery-certificate-reader").apply {
                isDaemon =
                    true
            }
        }

    @Volatile var lastReadFailure: String? = null
        private set

    init {
        require(pollIntervalMs > 0 && certificateRoot.isAbsolute)
        reader.scheduleWithFixedDelay({
            try {
                gate.acceptCertificate(RemoteRecoveryFiles.read(certificateRoot))
                lastReadFailure = null
            } catch (failure: Exception) {
                // 인증서가 없거나 불완전하거나 오래되었거나 권한이 다르면 응답을 내보내지 않는다.
                lastReadFailure = failure.javaClass.simpleName
            }
        }, 0, pollIntervalMs, TimeUnit.MILLISECONDS)
    }

    override fun awaitProtected(
        lineage: ClusterLineage,
        position: Long,
    ): CompletionStage<Unit> = gate.awaitProtected(lineage, position)

    val certifiedThrough: Long get() = gate.certifiedThrough

    override fun close() {
        reader.shutdownNow()
        gate.close()
    }
}
