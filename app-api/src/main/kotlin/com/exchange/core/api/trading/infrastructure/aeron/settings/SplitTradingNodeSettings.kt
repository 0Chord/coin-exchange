package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitClusterIds
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.ClusterMember
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.util.Collections

/** 일반 main의 역할 차단과 별개로 명시한 개발 실행만 허용한다. */
internal data class SplitTradingNodeSettings(
    val transport: DevelopmentFundingSettings,
    val role: TradingServiceRole,
    val configuration: SplitTradingConfiguration,
    val fundsIngressEndpoints: String,
    val matchingIngressEndpoints: String,
    val mode: String = "DISABLED",
    val matchingTargets: List<SplitMatchingTarget> = emptyList(),
    val fundsFragmentLimit: Int = TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT,
) {
    private val explicitTargets = matchingTargets.isNotEmpty()
    val targets: List<SplitMatchingTarget> =
        Collections.unmodifiableList(
            matchingTargets
                .ifEmpty {
                    listOf(
                        SplitMatchingTarget(configuration.matchingLineage, SplitClusterIds.DEFAULT_MATCHING, matchingIngressEndpoints),
                    )
                }.sortedWith(compareBy({ it.lineage.high }, { it.lineage.low })),
        )
    val resultDeliveryEnabled: Boolean get() = mode == "RESULT_SETTLEMENT_DEV"
    val clusterId: Int get() =
        if (role ==
            TradingServiceRole.FUNDS
        ) {
            SplitClusterIds.FUNDS
        } else {
            target(configuration.matchingLineage).clusterId
        }
    val lastPortOffset: Int get() = 6 + 2 * targets.size

    init {
        require(fundsFragmentLimit == TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT || fundsFragmentLimit == 24)
        configuration.requireTransportCompatible(resultDeliveryEnabled)
        require(mode == "ORDER_DELIVERY_DEV" || resultDeliveryEnabled) { "분리 역할은 명시한 개발 모드에서만 실행합니다" }
        if (resultDeliveryEnabled) configuration.requireResultDeliveryCompatible()
        require(role == TradingServiceRole.FUNDS || role == TradingServiceRole.MATCHING)
        require(transport.serviceRole == TradingServiceRole.INTEGRATED) {
            "기존 실행 설정의 역할 차단을 우회하지 않습니다"
        }
        require(transport.boundedManifest == configuration.topology.fundsManifest) { "실행 manifest와 고정 배치가 다릅니다" }
        require(transport.archiveFileSyncLevel == 2)
        require(transport.basePort <= 65535 - lastPortOffset) { "노드와 담당별 두 client의 연속 포트가 필요합니다" }
        require(fundsIngressEndpoints.isNotBlank() && matchingIngressEndpoints.isNotBlank())
        require(targets.size in 1..2 && targets.map { it.lineage }.distinct().size == targets.size)
        require(targets.map { it.lineage }.toSet() == configuration.matchingDeclarations.map { it.lineage }.toSet()) {
            "배치의 모든 매칭 담당에 연결 설정이 하나씩 필요합니다"
        }
        require(targets.all { it.clusterId >= 0 && it.clusterId != SplitClusterIds.FUNDS })
        require(targets.map { it.clusterId }.distinct().size == targets.size) { "매칭 cluster ID가 중복됐습니다" }
        require(explicitTargets || configuration.matchingDeclarations.size == 1)
        require(matchingIngressEndpoints == target(configuration.matchingLineage).ingressEndpoints) { "선택 담당 ingress가 다릅니다" }
        val funds = ingress(fundsIngressEndpoints)
        val matching = targets.associate { it.lineage to ingress(it.ingressEndpoints) }
        val endpoints = listOf(funds) + matching.values
        val ingressValues = endpoints.flatMap { it.values }
        require(ingressValues.distinct().size == ingressValues.size) { "클러스터별 ingress가 겹칩니다" }
        val own = if (role == TradingServiceRole.FUNDS) funds else matching.getValue(configuration.matchingLineage)
        val declared = ClusterMember.parse(transport.members).associate { it.id() to normalizeEndpoint(it.ingressEndpoint()) }
        require(own == declared) { "자기 역할의 멤버와 ingress 배치가 다릅니다" }
        val self = declared.getValue(transport.memberId)
        require(self.substringAfterLast(':').toInt() == transport.basePort) { "자기 ingress와 실제 노드 기본 포트가 다릅니다" }
        val localHosts = setOf(transport.advertisedHost.lowercase(), self.substringBeforeLast(':'))
        // 자기 ingress만 제외한다. 같은 그룹의 다른 멤버도 응답·서비스 포트와 겹치면 안 된다.
        val peers =
            endpoints.flatMap { group ->
                group.filterKeys { group !== own || it != transport.memberId }.values
            }
        require(
            peers.none { endpoint ->
                val port = endpoint.substringAfterLast(':').toInt()
                endpoint.substringBeforeLast(':') in localHosts &&
                    port <= transport.basePort + lastPortOffset && port + lastPortOffset >= transport.basePort
            },
        ) { "다른 멤버의 서비스·응답 포트가 자기 노드 포트와 겹칩니다" }
        require(transport.runRoot.normalize() == transport.runRoot && !Files.isSymbolicLink(transport.runRoot))
        require(TradingAeronRuntime.TERM_LENGTH_BYTES / 8 >= 32768 + 32) { "분리 메시지가 transport 한도를 넘습니다" }
    }

    fun hasFundsIngress(value: String): Boolean = ingress(value) == ingress(fundsIngressEndpoints)

    fun endpoint(
        matching: Boolean,
        lineage: ClusterLineage = configuration.matchingLineage,
    ): SplitOrderDeliveryEndpoint {
        val target = target(lineage)
        val index = targets.indexOf(target)
        return SplitOrderDeliveryEndpoint(
            transport.driverDirectory,
            if (matching) target.ingressEndpoints else fundsIngressEndpoints,
            transport.endpoint(7 + index * 2 + if (matching) 1 else 0),
            if (matching) target.clusterId else SplitClusterIds.FUNDS,
            configuration.inputContractVersion,
        )
    }

    private fun target(lineage: ClusterLineage): SplitMatchingTarget =
        requireNotNull(targets.singleOrNull { it.lineage == lineage }) { "등록되지 않은 매칭 담당입니다" }

    fun identityBytes(archivedConfiguration: SplitTradingConfiguration = configuration): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeUTF(
                    if (explicitTargets) {
                        "exchange-split-multiple-matching-run-v1"
                    } else if (resultDeliveryEnabled) {
                        "exchange-split-result-delivery-run-v1"
                    } else {
                        "exchange-split-order-delivery-run-v1"
                    },
                )
                out.writeUTF(mode)
                out.writeUTF(role.name)
                out.writeUTF(
                    if (resultDeliveryEnabled) archivedConfiguration.resultTopologySha256 else archivedConfiguration.topologySha256,
                )
                out.writeUTF(BoundedExecutionIdentity.artifactSha256)
                out.writeUTF(BoundedExecutionIdentity.schemaSha256)
                out.writeInt(clusterId)
                out.writeInt(transport.memberId)
                out.writeUTF(transport.members)
                out.writeUTF(transport.advertisedHost)
                out.writeUTF(transport.bindHost)
                out.writeInt(transport.basePort)
                out.writeUTF(fundsIngressEndpoints)
                out.writeUTF(matchingIngressEndpoints)
                out.writeInt(transport.archiveFileSyncLevel)
                if (explicitTargets) {
                    out.writeLong(configuration.matchingLineage.high)
                    out.writeLong(configuration.matchingLineage.low)
                    out.writeInt(targets.size)
                    for (target in targets) {
                        out.writeLong(target.lineage.high)
                        out.writeLong(target.lineage.low)
                        out.writeInt(target.clusterId)
                        out.writeUTF(target.ingressEndpoints)
                    }
                }
            }
            bytes.toByteArray()
        }

    companion object {
        private fun normalizeEndpoint(value: String): String {
            val host = value.substringBeforeLast(':').lowercase()
            val port = value.substringAfterLast(':').toInt()
            require(host.isNotBlank() && host != "0.0.0.0" && port in 1024..65535)
            return "$host:$port"
        }

        private fun ingress(value: String): Map<Int, String> {
            val pairs =
                value.split(',').map { part ->
                    val id = part.substringBefore('=').toInt()
                    require(id >= 0 && part.count { it == '=' } == 1)
                    id to normalizeEndpoint(part.substringAfter('='))
                }
            require(pairs.size in setOf(1, 3) && pairs.map { it.first }.distinct().size == pairs.size)
            require(pairs.map { it.second }.distinct().size == pairs.size)
            return pairs.toMap()
        }
    }
}
