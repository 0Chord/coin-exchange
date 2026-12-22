package com.exchange.core.api.trading.infrastructure.aeron.bootstrap

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.cluster.ConsensusModule
import io.aeron.cluster.MillisecondClusterClock
import io.aeron.cluster.service.ClusteredServiceContainer
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.agrona.ErrorHandler
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

internal class TradingNodeContexts private constructor(
    private val config: DevelopmentFundingSettings,
    private val clusterId: Int,
    private val snapshotChannel: String,
    private val errors: ErrorHandler,
) {
    fun requireAvailablePorts(lastOffset: Int) {
        val ports = mutableListOf<DatagramSocket>()
        try {
            (0..lastOffset).forEach { offset ->
                val socket = DatagramSocket(null)
                ports.add(socket)
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(config.bindHost, config.basePort + offset))
            }
        } finally {
            ports.forEach { it.close() }
        }
    }

    fun driver(sharedNetwork: Boolean = false): MediaDriver.Context =
        MediaDriver
            .Context()
            .aeronDirectoryName(config.driverDirectory)
            .dirDeleteOnStart(false)
            .dirDeleteOnShutdown(config.driverRoot != null)
            .spiesSimulateConnection(true)
            .socketRcvbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
            .socketSndbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
            .initialWindowLength(TradingAeronRuntime.RECEIVER_WINDOW_BYTES)
            .apply {
                if (sharedNetwork) {
                    threadingMode(ThreadingMode.SHARED_NETWORK)
                    sharedNetworkIdleStrategy(TradingAeronRuntime.idleStrategy())
                    conductorIdleStrategy(TradingAeronRuntime.idleStrategy())
                } else {
                    threadingMode(ThreadingMode.SHARED)
                    sharedIdleStrategy(TradingAeronRuntime.idleStrategy())
                }
            }.errorHandler(errors)

    fun archive(
        syncLevel: Int,
        mode: ArchiveThreadingMode,
    ): Archive.Context =
        Archive
            .Context()
            .aeronDirectoryName(config.driverDirectory)
            .archiveId(clusterId.toLong())
            .archiveDir(config.archiveDirectory.toFile())
            .deleteArchiveOnStart(false)
            .controlChannel(config.udp(4))
            .localControlChannel("aeron:ipc")
            .replicationChannel(config.udp(5))
            .recordingEventsEnabled(false)
            .segmentFileLength(TradingAeronRuntime.TERM_LENGTH_BYTES)
            .fileSyncLevel(syncLevel)
            .catalogFileSyncLevel(2)
            .threadingMode(mode)
            .idleStrategySupplier(TradingAeronRuntime::idleStrategy)
            .errorHandler(errors)

    fun consensus(ingressFragmentLimit: Int): ConsensusModule.Context =
        ConsensusModule
            .Context()
            .aeronDirectoryName(config.driverDirectory)
            .clusterId(clusterId)
            .clusterClock(MillisecondClusterClock())
            .clusterMemberId(config.memberId)
            .appointedLeaderId(if (config.clustered) -1 else config.memberId)
            .clusterMembers(config.members)
            .clusterDir(config.clusterDirectory.toFile())
            .deleteDirOnStart(false)
            .ingressChannel(TradingAeronRuntime.UDP_CHANNEL)
            .ingressFragmentLimit(ingressFragmentLimit)
            .logChannel("${TradingAeronRuntime.LOG_CHANNEL}|control-mode=manual|control=${config.endpoint(2)}")
            .replicationChannel(config.udp(6))
            .archiveContext(config.archiveClient())
            .snapshotChannel(snapshotChannel)
            .sessionTimeoutNs(TimeUnit.MILLISECONDS.toNanos(config.sessionTimeoutMs))
            .fileSyncLevel(2)
            .idleStrategySupplier(TradingAeronRuntime::idleStrategy)
            .errorHandler(errors)

    fun service(): ClusteredServiceContainer.Context =
        ClusteredServiceContainer
            .Context()
            .aeronDirectoryName(config.driverDirectory)
            .clusterId(clusterId)
            .serviceId(config.serviceId)
            .clusterDir(config.clusterDirectory.toFile())
            .archiveContext(config.archiveClient())
            .snapshotChannel(snapshotChannel)
            .idleStrategySupplier(TradingAeronRuntime::idleStrategy)
            .errorHandler(errors)

    companion object {
        fun funding(
            config: DevelopmentFundingSettings,
            errors: ErrorHandler,
        ) = TradingNodeContexts(config, config.clusterId, "aeron:ipc?term-length=64k|alias=snapshot", errors)

        fun split(
            settings: SplitTradingNodeSettings,
            errors: ErrorHandler,
        ) = TradingNodeContexts(settings.transport, settings.clusterId, "aeron:ipc?term-length=64k|alias=split-snapshot", errors)
    }
}
