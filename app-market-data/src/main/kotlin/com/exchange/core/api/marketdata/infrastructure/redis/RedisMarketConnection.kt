package com.exchange.core.api.marketdata.infrastructure.redis

import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisURI
import io.lettuce.core.SocketOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class RedisMarketConnection(
    private val client: RedisClient,
) : AutoCloseable {
    constructor(url: String) : this(RedisClient.create(RedisURI.create(url).apply { timeout = COMMAND_TIMEOUT }))

    private val lock = ReentrantLock()

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    private var closed = false

    init {
        client.options =
            ClientOptions
                .builder()
                .socketOptions(SocketOptions.builder().connectTimeout(COMMAND_TIMEOUT).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .requestQueueSize(MAX_PENDING_COMMANDS)
                .build()
    }

    fun commands(): RedisCommands<String, String> {
        connection?.let { return it.sync() }
        val acquired =
            try {
                lock.tryLock(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RedisConnectionException("공개 시세 Redis 연결이 중단됐습니다", error)
            }
        if (!acquired) throw RedisConnectionException("공개 시세 Redis 연결 시간이 초과됐습니다")
        try {
            if (closed) throw RedisConnectionException("공개 시세 Redis가 종료됐습니다")
            return (connection ?: client.connect().also { connection = it }).sync()
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            val current = connection
            connection = null
            client.use { current?.close() }
        }
    }

    private companion object {
        private const val MAX_PENDING_COMMANDS = 64
        private val COMMAND_TIMEOUT = Duration.ofMillis(250)
    }
}
