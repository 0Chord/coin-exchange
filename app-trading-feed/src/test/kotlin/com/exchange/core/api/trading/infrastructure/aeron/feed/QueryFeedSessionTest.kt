package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.common.MarketId
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.slf4j.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class QueryFeedSessionTest {
    private val market = "BTC-USDT"
    private val consumer = "query"
    private val stream = MatchingResultStream(ClusterLineage(1, 2), ClusterLineage(3, 4), MarketId(market), 1, 1)
    private val funds = mock(OrderQuerySourceClient::class.java)
    private val matching = mock(OrderQuerySourceClient::class.java)
    private val store = mock(OrderQueryFeedStore::class.java)
    private val progress =
        OrderQueryFeedProgress(
            consumer,
            7,
            mapOf(market to 5L),
            mapOf(market to 3L),
            OrderQueryLifecycle.READY,
            12,
            mapOf(market to 3L),
        )
    private val admissionAck = OrderQuerySourceCommand.Acknowledge(consumer, null, 7)
    private val settlementAck = OrderQuerySourceCommand.AcknowledgeSettlements(consumer, market, 3)
    private val matchingAck = OrderQuerySourceCommand.Acknowledge(consumer, market, 3)

    @Test
    fun `매칭 결과 5번을 저장해도 정산 3번까지만 저장됐다면 매칭 원본도 3번까지만 해제한다`() {
        val session = open()
        assertEquals(0, session.collect())
        val order = inOrder(funds, matching)
        order.verify(funds).request(admissionAck)
        order.verify(funds).request(settlementAck)
        order.verify(matching).request(matchingAck)
        verify(matching, never()).request(matchingAck.copy(through = 5))
    }

    @Test
    fun `정산 확인이 실패하면 매칭 원본을 해제하지 않고 다음 수집에서 같은 위치를 재시도한다`() {
        val session = open()
        `when`(funds.request(settlementAck))
            .thenReturn(OrderQuerySourceReply(1, "NOT_READY"), OrderQuerySourceReply(2, "ACKNOWLEDGED"))
        assertFailsWith<IllegalStateException> { session.collect() }
        verify(matching, never()).request(matchingAck)
        assertEquals(0, session.collect())
        verify(matching).request(matchingAck)
    }

    @Test
    fun `저장된 정산보다 자금 원본이 뒤로 가면 접수 확인도 보내지 않는다`() {
        val session = open(issued = 2)
        val failure = assertFailsWith<IllegalArgumentException> { session.collect() }
        assertEquals("settlement source prefix regressed for $market", failure.message)
        verify(funds, never()).request(admissionAck)
    }

    @Test
    fun `저장소가 복구 불가로 판정한 순번은 원본에 확인하지 않는다`() {
        val session = open(OrderQueryLifecycle.BLOCKED)
        assertFailsWith<FeedSourceConflict> { session.collect() }
        verify(funds, never()).request(admissionAck)
        verify(funds, never()).request(settlementAck)
        verify(matching, never()).request(matchingAck)
    }

    private fun open(
        lifecycle: OrderQueryLifecycle = OrderQueryLifecycle.READY,
        issued: Long = 3L,
    ): QueryFeedSession {
        val recovery = mock(OrderQueryRecoveryListener::class.java)
        `when`(recovery.verdict).thenReturn(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED))
        val description =
            OrderQuerySourceReply(
                1,
                "DESCRIBED",
                TradingServiceRole.FUNDS,
                stream.fundsLineage,
                consumerId = consumer,
                streams = mapOf(market to stream),
                contexts = mapOf(market to mock(TradingMarketContext::class.java)),
                progress =
                    listOf(
                        OrderQuerySourceProgress(null, 7, 0),
                        OrderQuerySourceProgress(market, 0, 0, issued, QueryFactsProgress(issued, 0, issued.toInt(), 120)),
                    ),
                capabilityVersion = 2,
            )
        `when`(funds.request(OrderQuerySourceCommand.Describe)).thenReturn(description)
        `when`(matching.request(OrderQuerySourceCommand.Describe)).thenReturn(
            description.copy(
                role = TradingServiceRole.MATCHING,
                lineage = stream.matchingLineage,
                progress = listOf(OrderQuerySourceProgress(market, 5, 0)),
            ),
        )
        `when`(store.progress()).thenReturn(progress)
        `when`(
            store.verifySources(
                OrderQuerySourceBounds(7, 0, true),
                mapOf(market to OrderQuerySourceBounds(5, 0, true)),
                mapOf(market to issued),
                progress,
            ),
        ).thenReturn(progress.copy(lifecycle = lifecycle))
        val ack = OrderQuerySourceReply(1, "ACKNOWLEDGED")
        `when`(funds.request(admissionAck)).thenReturn(ack)
        `when`(funds.request(settlementAck)).thenReturn(ack)
        `when`(matching.request(matchingAck)).thenReturn(ack)
        return QueryFeedSession.open(
            store,
            OrderQueryNamespace(stream.fundsLineage, setOf(market)),
            consumer,
            mapOf(market to "matching"),
            "funds",
            { if (it == "funds") funds else matching },
            recovery,
            mock(Logger::class.java),
        )
    }
}
