package com.exchange.core.api.trading.infrastructure.aeron.bootstrap

import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.FundsOrderDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.util.Collections

/** 실제 노드와 경량 검사에서 같은 담당별 조립을 사용한다. 자금 상태를 추가로 만들지 않는다. */
internal fun splitTradingDeliveryTasks(
    settings: SplitTradingNodeSettings,
    service: SplitTradingClusterAdapter,
    orderConnectionFactory: SplitOrderDeliveryConnectionFactory = AeronSplitOrderDeliveryConnectionFactory,
    resultConnectionFactory: SplitResultDeliveryConnectionFactory = AeronSplitResultDeliveryConnectionFactory,
    onFailure: (Throwable) -> Unit = {},
    nanoTime: () -> Long = System::nanoTime,
    legacyOrderFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)? = null,
    legacyResultFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? = null,
): SplitTradingDeliveryTasks {
    require(service.role == settings.role) { "작업 source와 실행 역할이 다릅니다" }
    require(settings.targets.size == 1 || (legacyOrderFactory == null && legacyResultFactory == null)) {
        "단일 담당 factory로 복수 담당 작업을 대체할 수 없습니다"
    }
    val orders =
        if (settings.role == TradingServiceRole.FUNDS) {
            settings.targets.map { target ->
                legacyOrderFactory?.invoke(service) ?: FundsOrderDeliveryAgent(
                    settings.configuration.forMatching(target.lineage),
                    service,
                    settings.endpoint(false, target.lineage),
                    settings.endpoint(true, target.lineage),
                    connectionFactory = orderConnectionFactory,
                    onFailure = onFailure,
                    nanoTime = nanoTime,
                )
            }
        } else {
            emptyList()
        }
    val result =
        if (settings.resultDeliveryEnabled && settings.role == TradingServiceRole.MATCHING) {
            legacyResultFactory?.invoke(service) ?: MatchingResultDeliveryAgent(
                settings.configuration,
                service,
                settings.endpoint(false),
                settings.endpoint(true),
                connectionFactory = resultConnectionFactory,
                onFailure = onFailure,
                nanoTime = nanoTime,
            )
        } else {
            null
        }
    return SplitTradingDeliveryTasks(orders, result)
}

/** 각 작업의 연결/재시도는 독립이고 모든 작업의 생명주기는 노드 하나가 소유한다. */
internal class SplitTradingDeliveryTasks(
    orders: List<FundsOrderDeliveryAgent>,
    val result: MatchingResultDeliveryAgent?,
) : AutoCloseable {
    val orders: List<FundsOrderDeliveryAgent> = Collections.unmodifiableList(orders.toList())
    val failure: Throwable? get() = orders.firstNotNullOfOrNull { it.failure } ?: result?.failure

    fun start() {
        try {
            orders.forEach { it.start() }
            result?.start()
        } catch (error: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    fun wake() {
        orders.forEach { it.wake() }
        result?.wake()
    }

    internal fun doWork(): Int = orders.sumOf { it.doWork() } + (result?.doWork() ?: 0)

    override fun close() {
        var first: Throwable? = null
        for (resource in listOfNotNull(result) + orders) {
            try {
                resource.close()
            } catch (error: Throwable) {
                if (first == null) first = error else first.addSuppressed(error)
            }
        }
        first?.let { throw it }
    }
}
