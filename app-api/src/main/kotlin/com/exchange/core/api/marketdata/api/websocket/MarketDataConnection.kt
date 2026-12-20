package com.exchange.core.api.marketdata.api.websocket

import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.WebSocketSession
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal class MarketDataConnection(
    val session: WebSocketSession,
) {
    private val lock = Any()
    private val wake = ArrayBlockingQueue<Unit>(1)
    private val controls = ArrayDeque<Map<String, Any>>()
    private val pending = LinkedHashMap<MarketDataTopic, MarketDataUpdate>()
    private val published = mutableMapOf<MarketDataTopic, MarketDataUpdate>()
    private var subscription: MarketDataSubscription? = null
    private var heartbeat = false
    private var notifiedRevision: String? = null
    private var revisionUpdate: Map<String, Any>? = null
    private var closing: CloseStatus? = null
    private var rateWindow = System.nanoTime()
    private var requests = 0

    fun acceptMessage(now: Long): Boolean =
        synchronized(lock) {
            if (now - rateWindow >= TimeUnit.SECONDS.toNanos(1)) {
                rateWindow = now
                requests = 0
            }
            closing == null && requests++ < MAX_REQUESTS_PER_SECOND
        }

    fun replace(next: MarketDataSubscription): Boolean =
        synchronized(lock) {
            if (closing != null || subscription?.id == next.id) return false
            if (controls.size == MAX_CONTROL_FRAMES) {
                stop(CloseStatus.POLICY_VIOLATION)
                return false
            }
            subscription = next
            notifiedRevision = null
            revisionUpdate = null
            pending.clear()
            published.clear()
            controls.addLast(mapOf("type" to "subscribed", "subscriptionId" to next.id))
            wake.offer(Unit)
            true
        }

    fun error(
        subscriptionId: String?,
        code: String,
    ) {
        synchronized(lock) {
            if (closing != null) return
            if (controls.size == MAX_CONTROL_FRAMES) {
                stop(CloseStatus.POLICY_VIOLATION)
                return
            }
            val message = mutableMapOf("type" to "error", "code" to code)
            if (subscriptionId != null) message["subscriptionId"] = subscriptionId
            controls.addLast(message)
            wake.offer(Unit)
        }
    }

    fun subscriptionFor(topic: MarketDataTopic): MarketDataSubscription? =
        synchronized(lock) {
            subscription?.takeIf { closing == null && topic in it.topics }
        }

    fun publish(
        target: MarketDataSubscription,
        topic: MarketDataTopic,
        update: MarketDataUpdate,
    ) {
        synchronized(lock) {
            if (closing != null || target !== subscription || published[topic] == update) return
            published[topic] = update
            pending[topic] = update
            wake.offer(Unit)
        }
    }

    fun marketRevision(revisions: Map<String, String>) {
        synchronized(lock) {
            val current = subscription ?: return
            val revision = revisions[current.marketId] ?: return
            if (closing != null || revision == notifiedRevision) return
            notifiedRevision = revision
            revisionUpdate = mapOf("type" to "marketRevision", "marketId" to current.marketId, "marketRevision" to revision)
            wake.offer(Unit)
        }
    }

    fun heartbeat() {
        synchronized(lock) {
            if (closing != null) return
            heartbeat = true
            wake.offer(Unit)
        }
    }

    fun nextMessage(): Map<String, Any>? {
        while (true) {
            synchronized(lock) {
                if (closing != null) return null
                controls.removeFirstOrNull()?.let { return it }
                revisionUpdate?.let {
                    revisionUpdate = null
                    return it
                }
                if (heartbeat) {
                    heartbeat = false
                    return mapOf("type" to "heartbeat")
                }
                val topic = pending.keys.firstOrNull()
                if (topic != null) {
                    val update = checkNotNull(pending.remove(topic))
                    return update.fields() + mapOf("subscriptionId" to checkNotNull(subscription).id, "topic" to topic.code)
                }
            }
            wake.take()
        }
    }

    fun stop(status: CloseStatus) {
        synchronized(lock) {
            if (closing != null) return
            closing = status
            wake.offer(Unit)
        }
    }

    fun closeStatus(): CloseStatus = synchronized(lock) { closing ?: CloseStatus.GOING_AWAY }

    private companion object {
        const val MAX_REQUESTS_PER_SECOND = 20
        const val MAX_CONTROL_FRAMES = 16
    }
}
