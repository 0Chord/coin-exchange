package com.exchange.core.api.config

import com.exchange.core.api.market.application.MemberTermsUseCase
import com.exchange.core.api.market.application.MemberTermsUseCaseImpl
import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnExpression("\${exchange.policy-admin.enabled:false} or \${exchange.policy-publication.enabled:false}")
internal class MemberTermsConfig {
    @Bean
    fun memberTermsUseCase(store: PostgresPolicyStore): MemberTermsUseCase = MemberTermsUseCaseImpl(store::current)
}
