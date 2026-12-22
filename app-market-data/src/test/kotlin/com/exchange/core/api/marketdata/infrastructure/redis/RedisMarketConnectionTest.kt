package com.exchange.core.api.marketdata.infrastructure.redis

import io.lettuce.core.RedisClient
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class RedisMarketConnectionTest {
    @Test
    fun `연결 종료가 실패해도 클라이언트를 한 번만 닫고 종료한 연결을 돌려주지 않는다`() {
        val client = mock(RedisClient::class.java)
        val connection = mock<StatefulRedisConnection<String, String>>()
        val commands = mock<RedisCommands<String, String>>()
        `when`(client.connect()).thenReturn(connection)
        `when`(connection.sync()).thenReturn(commands)
        val failure = IllegalStateException("connection")
        doThrow(failure).`when`(connection).close()
        val market = RedisMarketConnection(client)
        assertSame(commands, market.commands())

        assertSame(failure, assertFailsWith<IllegalStateException> { market.close() })
        assertFailsWith<RedisConnectionException> { market.commands() }
        market.close()
        verify(connection).close()
        verify(client).close()
    }
}
