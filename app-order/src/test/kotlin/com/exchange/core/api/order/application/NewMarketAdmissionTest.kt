package com.exchange.core.api.order.application

import com.exchange.core.common.MarketId
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NewMarketAdmissionTest {
    @Test
    fun `기존 마켓과 미등록 마켓은 초기 복구 확인 대상에서 제외한다`() {
        val admission = admission { error("복구 위치를 조회하지 않아야 한다") }

        assertTrue(admission.allows("BTC-USDT"))
        assertTrue(admission.allows("UNKNOWN"))
    }

    @Test
    fun `신규 마켓은 같은 버전이 확인될 때 열고 이후 조회 지연에도 주문을 받는다`() {
        var verified: Long? = null
        val admission = admission { verified }

        assertFalse(admission.allows("SUI-USDT"))
        verified = 6
        assertFalse(admission.allows("SUI-USDT"))
        verified = 8
        assertFalse(admission.allows("SUI-USDT"))
        verified = 7
        assertTrue(admission.allows("SUI-USDT"))
        verified = null
        assertTrue(admission.allows("SUI-BTC"))
    }

    private fun admission(verifiedVersion: () -> Long?) =
        NewMarketAdmission(
            originalMarkets = listOf(MarketId("BTC-USDT")),
            configuredMarkets = listOf(MarketId("BTC-USDT"), MarketId("SUI-USDT"), MarketId("SUI-BTC")),
            version = 7,
            verifiedVersion = verifiedVersion,
        )
}
