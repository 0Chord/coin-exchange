package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.MarketConfigurationActivationStatus
import com.exchange.core.api.market.application.model.MarketConfigurationRegistration
import com.exchange.core.api.market.application.model.MarketConfigurationRelease
import com.exchange.core.api.market.application.model.MarketConfigurationSummary

/** 등록된 마켓 버전은 변경하지 않는다. 등록과 활성화는 별도 명령이다. */
interface MarketConfigurationUseCase {
    fun register(
        version: Long,
        document: ByteArray,
    ): MarketConfigurationRegistration

    fun find(version: Long): MarketConfigurationRelease

    fun activate(
        version: Long,
        sha256: String,
    ): MarketConfigurationActivationStatus

    fun activationStatus(version: Long): MarketConfigurationActivationStatus

    fun list(
        beforeVersion: Long?,
        limit: Int,
    ): List<MarketConfigurationSummary>

    companion object {
        const val MAX_DOCUMENT_BYTES = 65_536
    }
}
