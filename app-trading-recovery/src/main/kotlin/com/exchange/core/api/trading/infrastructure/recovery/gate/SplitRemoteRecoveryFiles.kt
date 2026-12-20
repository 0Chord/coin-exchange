package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

object SplitRemoteRecoveryFiles {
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
