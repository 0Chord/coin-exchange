package com.exchange.core.api.trading.infrastructure.aeron.feed

/** 한 번의 수집 세션에서 같은 주소의 마켓은 하나의 연결을 공유한다. */
internal class FeedSourceClients(
    private val open: (String) -> OrderQuerySourceClient,
) : AutoCloseable {
    private val clients = linkedMapOf<String, OrderQuerySourceClient>()

    fun forIngress(ingress: String): OrderQuerySourceClient = clients.getOrPut(ingress) { open(ingress) }

    fun poll() {
        clients.values.forEach { it.poll() }
    }

    override fun close() {
        var failure: Throwable? = null
        for (client in clients.values) {
            try {
                client.close()
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure.addSuppressed(error)
                }
            }
        }
        clients.clear()
        failure?.let { throw it }
    }
}
