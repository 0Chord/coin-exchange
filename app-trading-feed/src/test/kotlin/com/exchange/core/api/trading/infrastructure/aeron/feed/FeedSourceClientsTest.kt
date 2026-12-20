package com.exchange.core.api.trading.infrastructure.aeron.feed

import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class FeedSourceClientsTest {
    @Test
    fun `주소별로 연결을 재사용하고 첫 종료가 실패해도 나머지를 닫으며 원본 오류를 보존한다`() {
        val funds = mock(OrderQuerySourceClient::class.java)
        val matching = mock(OrderQuerySourceClient::class.java)
        val fundsFailure = IllegalStateException("funds")
        val matchingFailure = IllegalStateException("matching")
        val conflict = IllegalArgumentException("원문 충돌")
        doThrow(fundsFailure).`when`(funds).close()
        doThrow(matchingFailure).`when`(matching).close()
        val opened = mutableListOf<String>()
        val clients =
            FeedSourceClients { ingress ->
                opened.add(ingress)
                if (ingress == "funds") funds else matching
            }
        val failure =
            assertFailsWith<IllegalArgumentException> {
                clients.use {
                    assertSame(funds, it.forIngress("funds"))
                    assertSame(matching, it.forIngress("matching"))
                    assertSame(matching, it.forIngress("matching"))
                    it.poll()
                    throw conflict
                }
            }

        assertEquals(listOf("funds", "matching"), opened)
        verify(matching).poll()
        verify(funds).close()
        verify(matching).close()
        assertSame(conflict, failure)
        assertSame(fundsFailure, failure.suppressed.single())
        assertSame(matchingFailure, fundsFailure.suppressed.single())
    }
}
