package com.exchange.core.api.config

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.gate.FileRecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.promotion.SplitRemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.protection.SplitRecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** 독립 백업 볼륨의 TRADING_GATEWAY_RECOVERY_ROOT를 읽기 전용으로 마운트한다.
 * 이 reader는 쓰기 API가 없으며, 공유 경로에서 인증서를 생성하거나 복구하지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
class RemoteRecoveryGateConfig {
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = ["TRADING_GATEWAY_PROTECTION"], havingValue = "remote")
    internal fun fileRecoveryDurabilityGate(environment: Environment): FileRecoveryDurabilityGate {
        val values = boundedGatewayEnvironment(environment)
        val settings = AeronGatewaySettings.from(values)
        val manifestFile = Path.of(requireNotNull(values["TRADING_GATEWAY_BOUNDED_MANIFEST"]))
        require(
            manifestFile.isAbsolute && Files.isRegularFile(manifestFile, NOFOLLOW_LINKS) &&
                Files.size(manifestFile) in 1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES,
        )
        val codec = BoundedTradingStateCodec()
        val manifestBytes = Files.readAllBytes(manifestFile)
        val manifest = codec.decodeManifest(manifestBytes)
        val root = Path.of(requireNotNull(values["TRADING_GATEWAY_RECOVERY_ROOT"]))
        require(root.isAbsolute && root.normalize() == root && Files.isDirectory(root, NOFOLLOW_LINKS))
        val epoch = requireNotNull(values["TRADING_GATEWAY_RECOVERY_AUTHORITY_EPOCH"]).toLong()
        require(epoch > 0)
        val pollMs = values["TRADING_GATEWAY_RECOVERY_POLL_INTERVAL_MS"]?.toLong() ?: 5
        require(pollMs in 1..1_000)
        return FileRecoveryDurabilityGate(
            root,
            manifest.lineage,
            epoch,
            RemoteRecoveryFiles.sha256(manifestBytes),
            maxPending = settings.queueCapacity + settings.maxInFlight,
            timeoutMs = settings.resultTimeoutMs,
            pollIntervalMs = pollMs,
        )
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = ["TRADING_GATEWAY_PROTECTION"], havingValue = "split-remote")
    internal fun splitRecoveryDurabilityGate(
        environment: Environment,
        archiveNodes: OrderQueryArchiveNodes,
    ): SplitRecoveryDurabilityGate {
        val values = boundedGatewayEnvironment(environment)
        val gateway = AeronGatewaySettings.from(values)
        val root = Path.of(requireNotNull(values["TRADING_GATEWAY_RECOVERY_ROOT"]))
        require(root.isAbsolute && root.normalize() == root && Files.isDirectory(root, NOFOLLOW_LINKS))
        val epoch = requireNotNull(values["TRADING_GATEWAY_RECOVERY_AUTHORITY_EPOCH"]).toLong()
        val funds = archiveNodes.funds.first()
        val matching = archiveNodes.matching.first()
        require(funds.hasFundsIngress(gateway.ingressEndpoints)) {
            "외부 보호 WAS의 거래 ingress와 자금 Archive 설정이 다릅니다"
        }
        val authorityId = requireNotNull(PrimaryProcessFence.boundAuthorityId(funds)) { "자금 외부 복구 권한을 먼저 준비해야 합니다" }
        require(PrimaryProcessFence.boundAuthorityId(matching) == authorityId) { "두 역할이 같은 외부 복구 권한을 사용해야 합니다" }
        val fundsEpoch = SplitRemoteRecoveryPromotion.requiredAuthorityEpoch(funds)
        val matchingEpoch = SplitRemoteRecoveryPromotion.requiredAuthorityEpoch(matching)
        require(fundsEpoch == matchingEpoch && (fundsEpoch == null || fundsEpoch == epoch)) {
            "WAS 권한 세대가 두 교체 Archive의 복구 권한과 다릅니다"
        }
        val pollMs = values["TRADING_GATEWAY_RECOVERY_POLL_INTERVAL_MS"]?.toLong() ?: 5
        val maxLagBytes = values["TRADING_GATEWAY_RECOVERY_MAX_LAG_BYTES"]?.toLong() ?: 16L * 1024 * 1024
        require(epoch > 0 && pollMs in 1..1_000 && maxLagBytes > 0)
        return SplitRecoveryDurabilityGate(
            root = root,
            funds = funds,
            matching = matching,
            authorityEpoch = epoch,
            authorityId = authorityId,
            maxPending = gateway.queueCapacity + gateway.maxInFlight,
            timeoutMs = gateway.resultTimeoutMs,
            pollIntervalMs = pollMs,
            maxLagBytes = maxLagBytes,
        )
    }
}

internal fun boundedGatewayEnvironment(environment: Environment): Map<String, String> {
    val names =
        listOf(
            "TRADING_GATEWAY_PROTECTION",
            "TRADING_GATEWAY_RUN_ROOT",
            "TRADING_GATEWAY_INGRESS_ENDPOINTS",
            "TRADING_GATEWAY_EGRESS_ENDPOINT",
            "TRADING_GATEWAY_QUEUE_CAPACITY",
            "TRADING_GATEWAY_MAX_IN_FLIGHT",
            "TRADING_GATEWAY_RESULT_TIMEOUT_MS",
            "TRADING_GATEWAY_DRAIN_TIMEOUT_MS",
            "TRADING_GATEWAY_STARTUP_TIMEOUT_MS",
            "TRADING_GATEWAY_BOUNDED_MANIFEST",
            "TRADING_GATEWAY_RECOVERY_ROOT",
            "TRADING_GATEWAY_RECOVERY_AUTHORITY_EPOCH",
            "TRADING_GATEWAY_RECOVERY_POLL_INTERVAL_MS",
            "TRADING_GATEWAY_RECOVERY_MAX_LAG_BYTES",
        )
    return names.mapNotNull { name -> environment.getProperty(name)?.let { name to it } }.toMap()
}
