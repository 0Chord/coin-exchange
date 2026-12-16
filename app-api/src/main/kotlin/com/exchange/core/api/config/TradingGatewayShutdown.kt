package com.exchange.core.api.config

import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.ContextClosedEvent
import org.springframework.core.Ordered

internal class TradingGatewayShutdown(
    private val gateway: BoundedAeronGateway,
    private val context: ApplicationContext,
) : ApplicationListener<ContextClosedEvent>,
    SmartLifecycle,
    Ordered {
    @Volatile private var running = false

    @Volatile private var contextClosing = false

    override fun supportsAsyncExecution(): Boolean = false

    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun onApplicationEvent(event: ContextClosedEvent) {
        if (event.applicationContext !== context) return
        contextClosing = true
        gateway.beginShutdown()
    }

    override fun getPhase(): Int = WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE - 1

    override fun isRunning(): Boolean = running

    override fun start() {
        running = true
    }

    override fun stop(callback: Runnable) {
        Thread.startVirtualThread {
            try {
                stop()
            } finally {
                callback.run()
            }
        }
    }

    override fun stop() {
        try {
            if (contextClosing) gateway.awaitShutdown()
        } finally {
            running = false
        }
    }
}
