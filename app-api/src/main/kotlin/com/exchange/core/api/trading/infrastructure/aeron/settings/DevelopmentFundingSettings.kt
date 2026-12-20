package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.ClusterMember
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 단일 실행과 세 노드 실행의 주소·멤버·경로. 기존 기록의 복구는 명시적으로 선택한다. */
internal data class DevelopmentFundingSettings(
    val runRoot: Path,
    val basePort: Int = 19700,
    val startupTimeoutMs: Long = 10_000,
    val resultTimeoutMs: Long = 5_000,
    val maxReplyAttempts: Int = 100,
    val replyTimeoutMs: Long = 100,
    val markets: MarketRegistry,
    val memberId: Int = 0,
    val advertisedHost: String = "127.0.0.1",
    val bindHost: String = advertisedHost,
    val clusterMembers: String? = null,
    val runId: String? = null,
    val archiveFileSyncLevel: Int = 2,
    val recoverExisting: Boolean = false,
    val boundedManifest: TradingClusterManifest? = null,
    val trustedBoundedControl: Boolean = false,
    /** 선택적으로 사용하는 휘발성 전송 루트다. Archive와 consensus 메타데이터는 runRoot 아래에 둔다. */
    val driverRoot: Path? = null,
    val serviceRole: TradingServiceRole = TradingServiceRole.INTEGRATED,
) {
    init {
        require(runRoot.isAbsolute) { "실행 루트는 절대 경로여야 합니다" }
        require(driverRoot == null || (driverRoot.isAbsolute && driverRoot.normalize() == driverRoot)) {
            "Driver 루트는 정규 절대 경로여야 합니다"
        }
        require(basePort in 1024..65528) { "연속 8개 포트가 필요합니다" }
        require(startupTimeoutMs in 1..60_000 && resultTimeoutMs in 1..60_000)
        require(maxReplyAttempts in 1..10_000 && replyTimeoutMs in 1..1_000)
        require(advertisedHost.isNotBlank() && advertisedHost != "0.0.0.0") { "도달 가능한 광고 주소가 필요합니다" }
        require(bindHost.isNotBlank())
        val configured = ClusterMember.parse(members)
        require(configured.size == 1 || configured.size == 3) { "개발 실행은 한 노드 또는 세 노드입니다" }
        require(configured.map { it.id() }.distinct().size == configured.size)
        require(configured.any { it.id() == memberId }) { "멤버 목록에 자기 ID가 없습니다" }
        require(runId == null || runId.matches(Regex("[a-z0-9-]{1,64}")))
        require(archiveFileSyncLevel in 0..2)
        if (boundedManifest != null) {
            require(archiveFileSyncLevel == 2) { "bounded HA profile requires sync2" }
            require(boundedManifest.executionArtifactSha256 == BoundedExecutionIdentity.artifactSha256) {
                "financial artifact differs from bounded manifest"
            }
            require(boundedManifest.schemaSha256 == BoundedExecutionIdentity.schemaSha256) { "wire schema differs from bounded manifest" }
        }
    }

    val market: MarketDefinition get() = markets.single().market
    val feePolicySnapshot: TradingFeePolicySnapshot get() = markets.single().feePolicySnapshot

    val driverDirectory: String =
        driverRoot?.let { root ->
            val owner =
                MessageDigest
                    .getInstance("SHA-256")
                    .digest(runRoot.toString().toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            root.resolve("exchange-node-$memberId-$owner").toString()
        } ?: runRoot.resolve("driver").toString()
    val archiveDirectory: Path get() = runRoot.resolve("archive")
    val clusterDirectory: Path get() = runRoot.resolve("cluster")
    val clusterId: Int get() = 97
    val serviceId: Int get() = 0
    val sessionTimeoutMs: Long get() = 10_000
    val keepAliveMs: Long get() = 500

    fun endpoint(portOffset: Int): String = "$advertisedHost:${basePort + portOffset}"

    fun udp(portOffset: Int): String = "aeron:udp?endpoint=${endpoint(portOffset)}"

    val members: String get() = clusterMembers ?: "$memberId,${(0..4).joinToString(",") { endpoint(it) }}"
    val ingressEndpoints: String get() = ClusterMember.parse(members).joinToString(",") { "${it.id()}=${it.ingressEndpoint()}" }
    val clustered: Boolean get() = ClusterMember.parse(members).size > 1

    fun archiveClient(): AeronArchive.Context =
        AeronArchive
            .Context()
            .aeronDirectoryName(driverDirectory)
            .controlRequestChannel("aeron:ipc")
            .controlResponseChannel("aeron:ipc")
            .messageTimeoutNs(TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs))

    companion object {
        fun marketsFrom(manifest: TradingClusterManifest): MarketRegistry =
            MarketRegistry(
                manifest.markets.map { context ->
                    ConfiguredMarket(context.market, context.feePolicySnapshot, manifest.assetScales[context.market.quoteAssetId])
                },
            )
    }
}
