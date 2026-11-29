package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.recovery.RemoteAeronBackup
import com.exchange.core.api.trading.infrastructure.recovery.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryWriter
import com.exchange.core.trading.TradingServiceRole
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.SPARSE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 외부 사본을 계속 인증하면서 WAS에 전달하는 확인만 시험에서 멈춘다. */
internal class GtcExternalRecoveryBackup private constructor(
    val root: Path,
    private val delivered: Path,
    private val certify: () -> Unit,
    private val stopSource: () -> Unit,
    private val sourceStatus: () -> String,
) : AutoCloseable {
    val fundsRoot: Path get() = root.resolve("funds")
    val matchingRoot: Path get() = root.resolve("matching")
    private val running = AtomicBoolean(true)
    private val failure = AtomicReference<Throwable?>()
    private val deliveryLock = ReentrantLock()
    private var deliver = false
    private var deliveredCut: SplitRemoteRecoveryCut? = null
    private val worker =
        Thread(::publish, "test-split-external-proof").apply {
            isDaemon = true
            start()
        }

    fun deliverAcknowledgements(enabled: Boolean) =
        deliveryLock.withLock {
            checkHealthy()
            deliver = enabled
            if (enabled) forwardSavedCut()
        }

    fun awaitSaved(
        fundsThrough: Long = 0,
        matchingThrough: Long = 0,
    ): SplitRemoteRecoveryCut = awaitCut(root, fundsThrough, matchingThrough)

    fun awaitDelivered(fundsThrough: Long): SplitRemoteRecoveryCut = awaitCut(delivered, fundsThrough, matchingThrough = 0)

    fun withExternalCapacityPressure(work: () -> Unit) {
        val retained =
            Files.walk(root).use { files ->
                files
                    .filter { path ->
                        !path.startsWith(fundsRoot.resolve("driver")) &&
                            !path.startsWith(matchingRoot.resolve("driver")) && Files.isRegularFile(path)
                    }.mapToLong { path ->
                        try {
                            Files.size(path)
                        } catch (_: NoSuchFileException) {
                            0L
                        }
                    }.sum()
            }
        val maxBytes = SplitRemoteRecoveryWriter.DEFAULT_MAX_RETAINED_BYTES
        val reserveBytes = SplitRemoteRecoveryWriter.DEFAULT_RESERVE_BYTES
        val addedBytes = maxBytes - reserveBytes / 2 - retained
        check(addedBytes > 0) { "백업에 용량 시험 여유가 없습니다: $retained" }
        val padding = root.resolve("test-retention-pressure")
        try {
            FileChannel.open(padding, CREATE_NEW, WRITE, SPARSE).use { channel ->
                check(channel.write(ByteBuffer.wrap(byteArrayOf(0)), addedBytes - 1) == 1)
                channel.force(true)
            }
            awaitCapacityAcknowledgement(admissionsOpen = false)
            work()
        } finally {
            Files.deleteIfExists(padding)
        }
        awaitCapacityAcknowledgement(admissionsOpen = true)
    }

    private fun awaitCapacityAcknowledgement(admissionsOpen: Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        do {
            checkHealthy()
            val saved = SplitRemoteRecoveryFiles.read(root)
            val received = SplitRemoteRecoveryFiles.read(delivered)
            if (saved.admissionsOpen == admissionsOpen && received.admissionsOpen == admissionsOpen) return
            Thread.sleep(25)
        } while (System.nanoTime() < deadline)
        error("외부 용량 판정이 발행·전달되지 않았습니다: 접수 가능 $admissionsOpen, ${sourceStatus()}")
    }

    private fun awaitCut(
        proofRoot: Path,
        fundsThrough: Long,
        matchingThrough: Long,
    ): SplitRemoteRecoveryCut {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val proof = proofRoot.resolve(SplitRemoteRecoveryFiles.FILE_NAME)
        while (System.nanoTime() < deadline) {
            checkHealthy()
            if (Files.isRegularFile(proof)) {
                val cut = SplitRemoteRecoveryFiles.read(proofRoot)
                if (cut.funds.appliedThrough >= fundsThrough && cut.matching.appliedThrough >= matchingThrough) return cut
            }
            Thread.sleep(25)
        }
        val savedCut = runCatching { SplitRemoteRecoveryFiles.read(root) }.getOrNull()
        val receivedCut = runCatching { SplitRemoteRecoveryFiles.read(delivered) }.getOrNull()
        error(
            "$proofRoot 외부 기록 위치를 기다리다 기한을 넘겼습니다. 요청 자금 $fundsThrough, 매칭 $matchingThrough, " +
                "저장 자금 ${savedCut?.funds?.appliedThrough}, 전달 자금 ${receivedCut?.funds?.appliedThrough}. ${sourceStatus()}",
        )
    }

    private fun publish() {
        try {
            while (running.get()) {
                checkHealthy()
                certify()
                deliveryLock.withLock {
                    if (deliver) forwardSavedCut()
                }
                Thread.sleep(10)
            }
        } catch (interrupted: InterruptedException) {
            if (running.get()) failure.set(interrupted)
        } catch (error: Throwable) {
            failure.set(error)
        }
    }

    private fun forwardSavedCut() {
        val source = root.resolve(SplitRemoteRecoveryFiles.FILE_NAME)
        if (!Files.isRegularFile(source)) return
        val cut = SplitRemoteRecoveryFiles.read(root)
        if (cut == deliveredCut) return
        RemoteRecoveryFiles.writeForced(delivered.resolve(SplitRemoteRecoveryFiles.FILE_NAME), cut.encode())
        deliveredCut = cut
    }

    private fun checkHealthy() {
        failure.get()?.let { throw AssertionError("외부 백업 실행에 실패했습니다", it) }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        worker.interrupt()
        try {
            worker.join(30_000)
            check(!worker.isAlive) { "외부 확인 작업을 회수하지 못했습니다" }
            checkHealthy()
        } finally {
            stopSource()
        }
    }

    companion object {
        fun start(
            root: Path,
            delivered: Path,
            cluster: GtcRestartCluster,
            authorityEpoch: Long,
            remoteHost: GtcExternalBackupHost? = null,
        ): GtcExternalRecoveryBackup {
            Files.createDirectories(delivered)
            if (remoteHost != null) {
                val remote = remoteHost.start(root.fileName.toString(), cluster, authorityEpoch)
                return GtcExternalRecoveryBackup(remote.root, delivered, remote::checkHealthy, remote::close, remote::output)
            }
            Files.createDirectories(root)
            val fundsSettings = cluster.nodeSettings(TradingServiceRole.FUNDS)
            val matchingSettings = cluster.nodeSettings(TradingServiceRole.MATCHING)
            val funds =
                RemoteAeronBackup.launchSplit(
                    root.resolve("funds"),
                    fundsSettings,
                    "127.0.0.1",
                    cluster.backupPort(TradingServiceRole.FUNDS),
                    authorityEpoch,
                )
            try {
                val matching =
                    RemoteAeronBackup.launchSplit(
                        root.resolve("matching"),
                        matchingSettings,
                        "127.0.0.1",
                        cluster.backupPort(TradingServiceRole.MATCHING),
                        authorityEpoch,
                    )
                try {
                    val coordinator = SplitRemoteRecoveryWriter(root, funds, matching, fundsSettings.configuration)
                    return GtcExternalRecoveryBackup(
                        root,
                        delivered,
                        certify = { coordinator.certify() },
                        stopSource = { funds.use { matching.use { coordinator.close() } } },
                        sourceStatus = {
                            "자금 ${funds.certificate}, 매칭 ${matching.certificate}, " +
                                "자금 오류 ${funds.lastCertificationFailure}, 매칭 오류 ${matching.lastCertificationFailure}"
                        },
                    )
                } catch (failure: Throwable) {
                    matching.close()
                    throw failure
                }
            } catch (failure: Throwable) {
                funds.close()
                throw failure
            }
        }
    }
}
