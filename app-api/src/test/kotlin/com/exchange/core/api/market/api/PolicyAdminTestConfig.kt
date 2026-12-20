package com.exchange.core.api.market.api

import com.exchange.core.api.config.PolicyAdminConfig
import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.common.MarketId
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyOutcome
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

@Import(PolicyAdminConfig::class, PolicyAdminController::class)
class PolicyAdminTestConfig {
    @Bean
    fun policyLineage(): String = "1:2"

    @Bean
    fun policyAssignments(): List<PolicyAssignment> = listOf(PolicyAssignment(MarketId("BTC-KRW"), 0, "3:4", 1))

    @Bean
    fun policyDelivery() =
        PolicyDelivery { change, _ ->
            PolicyDecision(
                change.changeSeq,
                change.changeId,
                PolicyCodec.hash(PolicyCodec.encodeChange(change)),
                PolicyOutcome.APPLIED,
                91L,
                1L,
                1L,
            )
        }
}
