package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.backup.RemoteAeronBackup
import com.exchange.core.api.trading.infrastructure.recovery.backup.SplitRemoteRecoveryWriter
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 보존 호스트에서 자금·매칭 백업을 함께 실행한다. */
object SplitRemoteRecoveryBackupMain {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 7) {
            "usage: <backup-root> <advertised-host> <funds-backup-port> <matching-backup-port> " +
                "<epoch> <funds.properties> <matching.properties>"
        }
        val root = Path.of(args[0])
        require(root.isAbsolute && root.normalize() == root && !Files.exists(root))
        val host = args[1]
        val fundsPort = args[2].toInt()
        val matchingPort = args[3].toInt()
        val epoch = args[4].toLong()
        val funds = loadSplitRecoverySettings(Path.of(args[5]))
        val matching = loadSplitRecoverySettings(Path.of(args[6]))
        require(funds.role == TradingServiceRole.FUNDS && matching.role == TradingServiceRole.MATCHING)
        require(funds.configuration.resultTopologySha256 == matching.configuration.resultTopologySha256)
        require(kotlin.math.abs(fundsPort - matchingPort) >= 10)
        Files.createDirectory(root)
        val maxRetainedBytes =
            System.getenv("SPLIT_RECOVERY_MAX_RETAINED_BYTES")?.toLong() ?: SplitRemoteRecoveryWriter.DEFAULT_MAX_RETAINED_BYTES
        val reserveBytes =
            System.getenv("SPLIT_RECOVERY_RESERVE_BYTES")?.toLong() ?: SplitRemoteRecoveryWriter.DEFAULT_RESERVE_BYTES
        val stopping = AtomicBoolean()
        val stopped = CountDownLatch(1)
        val shutdown =
            Thread({
                stopping.set(true)
                stopped.await(30, TimeUnit.SECONDS)
            }, "split-backup-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            RemoteAeronBackup.launchSplit(root.resolve("funds"), funds, host, fundsPort, epoch).use { fundsBackup ->
                RemoteAeronBackup.launchSplit(root.resolve("matching"), matching, host, matchingPort, epoch).use { matchingBackup ->
                    val coordinator =
                        SplitRemoteRecoveryWriter(
                            root,
                            fundsBackup,
                            matchingBackup,
                            funds.configuration,
                            maxRetainedBytes,
                            reserveBytes,
                        )
                    coordinator.use {
                        while (!stopping.get()) {
                            coordinator.certify()
                            Thread.sleep(10)
                        }
                    }
                }
            }
        } finally {
            stopped.countDown()
            if (!stopping.get()) Runtime.getRuntime().removeShutdownHook(shutdown)
        }
    }
}

internal fun loadSplitRecoverySettings(path: Path): SplitTradingNodeSettings {
    val properties = Properties()
    Files.newInputStream(path).use { properties.load(it) }
    val values = properties.stringPropertyNames().associateWith(properties::getProperty)
    return SplitClusterSettings(values).node()
}
