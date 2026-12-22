package com.exchange.core.api.trading.infrastructure.aeron

import kotlin.test.Test
import kotlin.test.assertTrue

class DockerOrderReplicationTest {
    @Test
    fun `접수와 재전송 충돌 및 RDB 다중 마켓 공유 자금을 각각 빈 세 노드 클러스터에서 대조한다`() {
        val failures = mutableListOf<String>()

        fun verify(
            name: String,
            verification: DockerFundingVerification,
        ) {
            val result = verification.run()
            if (!result.succeeded) failures.add("$name: ${result.issues}\n보고서: ${verification.reportDirectory}")
        }

        val first = OrderReplicationScenario.entries.first()
        DockerFundingVerification(first).use { owner ->
            verify(first.name, owner)
            for (scenario in OrderReplicationScenario.entries.drop(1)) {
                DockerFundingVerification(scenario, owner.image).use { verify(scenario.name, it) }
            }
            for (scenario in ConcurrentOrderReplicationScenario.entries) {
                DockerFundingVerification(sharedImage = owner.image, concurrentScenario = scenario).use {
                    verify("CONCURRENT_$scenario", it)
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}
