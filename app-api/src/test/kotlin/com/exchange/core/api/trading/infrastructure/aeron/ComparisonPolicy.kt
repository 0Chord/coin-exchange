package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64

/** 고정 설정과 같은 호가 및 수수료를 정식 서명 경로로 발행한다. */
internal class ComparisonPolicy(
    manifest: TradingClusterManifest,
    configuration: SplitTradingConfiguration,
) {
    private val seed = PolicyTopology.seed(manifest, configuration.topology.assignments)
    private val release = PolicyValidation.revise(seed, seed.copy(version = 1))
    private val frames =
        PolicyTransfer.transfer(
            TradingPolicyChange(
                PolicyTopology.lineage(manifest.lineage),
                1,
                "gtc-comparison",
                "",
                manifest.configurationVersion,
                0,
                release,
            ),
        )
    val releaseHash = PolicyCodec.hash(PolicyCodec.encodeRelease(release))
    val marketRevision = release.markets.single().marketRevision
    val memberRevision = 0L

    fun sign(directory: Path) {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val privateKey = Base64.getEncoder().encodeToString(pair.private.encoded)
        Files.writeString(directory.resolve("policy-public.key"), Base64.getEncoder().encodeToString(pair.public.encoded))
        frames.forEachIndexed { index, frame ->
            Files.write(directory.resolve("policy-$index.sig"), PolicySignature.sign(frame, privateKey))
        }
    }

    fun publish(
        client: SplitOrderDeliveryClient,
        directory: Path,
    ) {
        frames.forEachIndexed { index, frame ->
            val signature = Files.readAllBytes(directory.resolve("policy-$index.sig"))
            val reply = client.request(SplitOrderDeliveryCommand.ApplyPolicy(frame, signature))
            check(reply.code == "POLICY") { reply }
            val policy = checkNotNull(reply.policy)
            if (index == frames.lastIndex) {
                val decision = checkNotNull(policy.decision)
                check(decision.outcome == PolicyOutcome.APPLIED && decision.policyVersion == release.version) { decision }
            } else {
                check(policy.status == "READY") { policy }
            }
        }
    }

    fun verify(receipt: AdmissionReceipt) {
        val stamp = checkNotNull(receipt.stamp)
        check(stamp.policyVersion == release.version && stamp.configurationVersion == release.configurationVersion)
        check(stamp.releaseHash == releaseHash && stamp.configurationHash == release.configurationHash)
        check(stamp.marketRevision == marketRevision && stamp.memberRevision == memberRevision)
        check(stamp.tierId == release.defaultTierId && !stamp.assigned)
    }
}
