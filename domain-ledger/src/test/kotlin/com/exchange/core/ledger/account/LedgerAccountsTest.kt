package com.exchange.core.ledger.account

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerAccountsTest {
    private val krw = AssetId("KRW")

    @Test
    fun `기존 계정 문자열에서 사용자 ID 내부의 콜론과 한글을 그대로 읽는다`() {
        val user = UserId("group:구매자")
        assertEquals("USER:group:구매자:KRW:AVAILABLE", LedgerAccounts.available(user, krw))
        assertEquals("USER:group:구매자:KRW:HOLD", LedgerAccounts.hold(user, krw))
        for (type in UserAccountType.entries) {
            val account = LedgerAccounts.parseUserAccount("USER:group:구매자:KRW:${type.name}", krw)
            assertEquals(UserLedgerAccount(user, type), account)
        }
    }

    @Test
    fun `분개 자산과 종류가 일치하는 사용자 계정만 읽는다`() {
        for (invalid in listOf("USER:a:BTC:HOLD", "USER:a:KRW:hold", "USER: :KRW:HOLD", "USER:a:KRW:OTHER", "USER:KRW:AVAILABLE")) {
            assertNull(LedgerAccounts.parseUserAccount(invalid, krw), invalid)
        }
    }

    @Test
    fun `분개 자산의 개발 자금과 수수료 수익만 시스템 계정으로 인정한다`() {
        assertEquals("SYSTEM:KRW:DEVELOPMENT_FUNDING", LedgerAccounts.developmentFunding(krw))
        assertEquals("SYSTEM:KRW:FEE_REVENUE", LedgerAccounts.feeRevenue(krw))
        assertTrue(LedgerAccounts.isSystemAccount("SYSTEM:KRW:DEVELOPMENT_FUNDING", krw))
        assertTrue(LedgerAccounts.isSystemAccount("SYSTEM:KRW:FEE_REVENUE", krw))
        assertFalse(LedgerAccounts.isFeeRevenue("SYSTEM:KRW:DEVELOPMENT_FUNDING", krw))
        assertTrue(LedgerAccounts.isFeeRevenue("SYSTEM:KRW:FEE_REVENUE", krw))
        assertFalse(LedgerAccounts.isSystemAccount("USER:a:KRW:HOLD", krw))
        assertFalse(LedgerAccounts.isSystemAccount("SYSTEMX:KRW:DEVELOPMENT_FUNDING", krw))
        assertFalse(LedgerAccounts.isSystemAccount("SYSTEM:BTC:FEE_REVENUE", krw))
        assertFalse(LedgerAccounts.isSystemAccount("SYSTEM:KRW:OTHER", krw))
    }
}
