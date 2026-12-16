package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.gateway.AeronOrderGateway
import com.exchange.core.api.trading.infrastructure.aeron.gateway.GatewayOrderTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import java.nio.file.Path
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GatewayStartupTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `접수 게이트웨이 기동을 취소하면 연결 소유자가 자원을 닫고 호출자의 인터럽트를 보존한다`() {
        val transport = mock(GatewayOrderTransport::class.java)
        val markets = MarketRegistry(listOf(ConfiguredMarket.BTC_USDT))
        val interrupted = interruptStartup { settings -> AeronOrderGateway(settings, markets) { transport } }
        verify(transport).close()
        assertTrue(interrupted)
    }

    @Test
    fun `토큰 게이트웨이 기동을 취소하면 연결 소유자가 자원을 닫고 호출자의 인터럽트를 보존한다`() {
        val transport = mock(BoundedGatewayTransport::class.java)
        val interrupted = interruptStartup { settings -> BoundedAeronGateway(settings) { transport } }
        verify(transport).close()
        assertTrue(interrupted)
    }

    private fun interruptStartup(create: (AeronGatewaySettings) -> AutoCloseable): Boolean {
        val settings = AeronGatewaySettings(directory.resolve("gateway"), "0=127.0.0.1:12340", "127.0.0.1:12341")
        try {
            Thread.currentThread().interrupt()
            assertFailsWith<InterruptedException> { create(settings).close() }
            return Thread.currentThread().isInterrupted
        } finally {
            Thread.interrupted()
        }
    }
}
