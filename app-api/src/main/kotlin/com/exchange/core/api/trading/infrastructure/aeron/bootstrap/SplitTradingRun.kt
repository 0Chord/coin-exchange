package com.exchange.core.api.trading.infrastructure.aeron.bootstrap

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.promotion.SplitRemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/** 같은 실행물·고정 설정·기록만 재사용하며 통합 역할의 식별 형식은 유지한다. */
internal class SplitTradingRun(
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        fun open(settings: SplitTradingNodeSettings): SplitTradingRun {
            val config = settings.transport
            val root = config.runRoot
            val expected = settings.identityBytes(settings.configuration.genesisConfiguration)
            if (config.recoverExisting) {
                require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "복구할 분리 실행 루트가 없습니다" }
                SplitRemoteRecoveryPromotion.requireStartupAllowed(settings)
                val identity = root.resolve("split-recovery-identity.bin")
                require(Files.isRegularFile(identity, NOFOLLOW_LINKS) && Files.size(identity) in 1..1_048_576)
                require(Files.readAllBytes(identity).contentEquals(expected)) {
                    "분리 실행물·배치·연결 설정이 원래 기록과 다릅니다"
                }
                for (file in listOf(config.archiveDirectory.resolve("archive.catalog"), config.clusterDirectory.resolve("recording.log"))) {
                    require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) { "분리 복구 기록이 없습니다" }
                }
            } else {
                require(settings.configuration.previousConfiguration == null) { "새로운 실행에 기존 마켓 활성화 이력을 사용할 수 없습니다" }
                Files.createDirectory(root)
            }
            val channel = FileChannel.open(root.resolve("recovery.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                val lock = checkNotNull(channel.tryLock()) { "동일 분리 기록은 한 노드만 소유합니다" }
                PrimaryProcessFence.recordRunningOwner(settings)
                if (!config.recoverExisting) {
                    FileChannel.open(root.resolve("split-recovery-identity.bin"), CREATE_NEW, WRITE).use { output ->
                        val buffer = java.nio.ByteBuffer.wrap(expected)
                        while (buffer.hasRemaining()) output.write(buffer)
                        output.force(true)
                    }
                }
                return SplitTradingRun(channel, lock)
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
    }
}
