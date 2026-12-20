package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.trading.admission.OrderAdmissionResult
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.exchange.core.api.trading.infrastructure.codec.generated.AdmissionRejected as WireRejected

class AdmissionResultCompatibilityTest {
    @Test
    fun `기존 도메인 이름 매핑 검증 경계는 사유 8을 읽고 새 사유 9는 거절한다`() {
        val oldReason = "0e0003005700020008081a01722201752a016d32016f".hexToByteArray()
        val newReason = "0e0003005700020008091a01722201752a016d32016f".hexToByteArray()

        assertEquals(OrderAdmissionResult.Reason.REQUEST_CONTENT_CONFLICT, legacyReasonBoundary(oldReason))
        assertFailsWith<AdmissionMessageException> { legacyReasonBoundary(newReason) }
    }

    /** #97의 도메인 이름 매핑 검증만 고정한다. 구버전 런타임 전체를 실행하는 fixture는 아니다. */
    private fun legacyReasonBoundary(bytes: ByteArray): OrderAdmissionResult.Reason =
        AdmissionMessageFormat.readValues {
            val reader = AdmissionMessageReader(bytes, 0, bytes.size)
            val message = reader.parse(WireRejected.parser())
            OrderAdmissionResult.Reason.valueOf(message.reason.name)
        }
}
