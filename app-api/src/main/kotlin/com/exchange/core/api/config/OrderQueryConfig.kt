package com.exchange.core.api.config

import com.exchange.core.api.trading.application.BalanceQueryUseCase
import com.exchange.core.api.trading.application.BalanceQueryUseCaseImpl
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.CandleQueryUseCaseImpl
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryStore
import com.exchange.core.api.trading.infrastructure.aeron.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.ArchiveReplayReuseMetrics
import com.exchange.core.api.trading.infrastructure.aeron.OrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.splitTradingSettings
import com.exchange.core.api.trading.infrastructure.persistence.CandleProjectionWorker
import com.exchange.core.api.trading.infrastructure.persistence.PostgresBalanceProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.api.trading.infrastructure.recovery.SplitRecoveryDurabilityGate
import com.exchange.core.trading.ClusterLineage
import com.exchange.core.trading.TradingServiceRole
import io.aeron.cluster.ClusterMember
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/** 주문 접수와 같은 WAS에서 공용 RDB 연결과 마이그레이션을 사용하는 조회 구성이다. */
@Configuration(proxyBeanMethods = false)
class OrderQueryConfig {
    @Bean
    fun orderQueryNamespace(environment: Environment): OrderQueryNamespace {
        val prefix = "exchange.order-query."
        require(environment.getProperty(prefix + "source", "live") in setOf("live", "archive")) { "잘못된 주문 조회 원본 설정입니다" }
        val markets = environment.getRequiredProperty(prefix + "supported-markets").split(',').map(String::trim)
        require(markets.none(String::isBlank) && markets.distinct().size == markets.size) { "invalid order query markets" }
        return OrderQueryNamespace(
            ClusterLineage(
                environment.getRequiredProperty(prefix + "funds-lineage-high").toLong(),
                environment.getRequiredProperty(prefix + "funds-lineage-low").toLong(),
            ),
            markets.toSet(),
        )
    }

    @Bean
    fun orderQueryStore(
        namespace: OrderQueryNamespace,
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: PlatformTransactionManager,
    ): PostgresOrderQueryStore {
        val store = PostgresOrderQueryStore(namespace, jdbc, transactionManager)
        store.initialize()
        // 기존 DB가 READY여도 이 WAS의 원본 재검증 전에는 조회를 열지 않는다.
        store.suspendSourceReads()
        return store
    }

    @Bean("orderQueryUseCase")
    internal fun orderQueryUseCase(
        store: OrderQueryStore,
        orderBook: ObjectProvider<PublicOrderBookWorker>,
    ): OrderQueryUseCase =
        OrderQueryUseCase(store) {
            orderBook.ifAvailable?.read() ?: PublicOrderBookQueryResult(OrderQueryCode.QUERY_NOT_READY)
        }

    @Bean
    fun orderQueryFeedStore(
        store: PostgresOrderQueryStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresOrderQueryFeedStore = PostgresOrderQueryFeedStore(store, jdbc)

    @Bean
    internal fun candleProjection(
        store: PostgresOrderQueryStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresCandleProjection = PostgresCandleProjection(store, jdbc)

    @Bean
    internal fun candleQueryUseCase(projection: PostgresCandleProjection): CandleQueryUseCase = CandleQueryUseCaseImpl(projection)

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["consumer-id"])
    internal fun candleProjectionWorker(
        namespace: OrderQueryNamespace,
        projection: PostgresCandleProjection,
    ): CandleProjectionWorker = CandleProjectionWorker(namespace.markets, projection)

    @Bean
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun balanceProjection(
        store: PostgresOrderQueryStore,
        ledger: PostgresOrderQueryFeedStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresBalanceProjection = PostgresBalanceProjection(store, ledger, jdbc)

    @Bean
    internal fun balanceQueryUseCase(
        balances: ObjectProvider<PostgresBalanceProjection>,
        archive: ObjectProvider<ArchiveOrderQueryFeedWorker>,
    ): BalanceQueryUseCase =
        BalanceQueryUseCaseImpl({ archive.ifAvailable?.balanceStatus }) { userId, assetId ->
            balances.getObject().read(userId, assetId)
        }

    /** 원본 보존 capability와 같은 consumer 설정이 공급되면 동일 WAS에서 반영을 시작한다. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["consumer-id"])
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "live", matchIfMissing = true)
    internal fun orderQueryFeedWorker(
        feed: OrderQueryFeedStore,
        namespace: OrderQueryNamespace,
        environment: Environment,
    ): OrderQueryFeedWorker {
        val matchingIngressEntries = environment.getRequiredProperty("exchange.order-query.matching-ingress").split(';')
        val matchingIngressByMarket =
            matchingIngressEntries.associate { entry ->
                require(entry.count { character -> character == '@' } == 1) { "matching query address must be MARKET@ingress" }
                val market = entry.substringBefore('@')
                val ingress = entry.substringAfter('@')
                market to ingress
            }
        require(matchingIngressByMarket.size == matchingIngressEntries.size) { "duplicate query market" }
        return OrderQueryFeedWorker(
            store = feed,
            namespace = namespace,
            consumerId = environment.getRequiredProperty("exchange.order-query.consumer-id"),
            settings = AeronGatewaySettings.from(boundedGatewayEnvironment(environment)),
            matchingIngress = matchingIngressByMarket,
        )
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun archiveOrderQueryFeedWorker(
        feed: OrderQueryFeedStore,
        namespace: OrderQueryNamespace,
        environment: Environment,
        balances: PostgresBalanceProjection,
        archiveNodes: OrderQueryArchiveNodes,
        protection: ObjectProvider<SplitRecoveryDurabilityGate>,
    ): ArchiveOrderQueryFeedWorker {
        val configuration = archiveNodes.funds.first().configuration
        return ArchiveOrderQueryFeedWorker(
            store = feed,
            namespace = namespace,
            consumerId = environment.getRequiredProperty("exchange.order-query.consumer-id"),
            configuration = configuration,
            fundsSource = archiveNodes.openFundsSource(),
            matchingSources = mapOf(configuration.matchingLineage to archiveNodes.openMatchingSource()),
            applyBalances = { context -> balances.hasPendingPage() && balances.applyNextPage(context) },
            protection = protection.ifAvailable,
        )
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["order-book-enabled"], havingValue = "true")
    internal fun publicOrderBookWorker(
        namespace: OrderQueryNamespace,
        archiveNodes: OrderQueryArchiveNodes,
        protection: ObjectProvider<SplitRecoveryDurabilityGate>,
    ): PublicOrderBookWorker {
        val configuration = archiveNodes.matching.first().configuration
        val context = configuration.matchingConfiguration.markets.single()
        val market = context.market.marketId.value
        require(namespace.fundsLineage == configuration.fundsLineage && namespace.markets == setOf(market)) {
            "공개 호가의 원본 계보 또는 마켓 설정이 조회 설정과 다릅니다"
        }
        val gate = protection.ifAvailable
        val protectedThrough =
            if (gate == null) {
                null
            } else {
                {
                    val ready = gate.orderGate.current.verdict.status == OrderQueryRecoveryStatus.READY
                    if (ready) gate.cut?.matching?.appliedThrough else null
                }
            }
        return PublicOrderBookWorker(configuration, newSource = { archiveNodes.openMatchingSource(protectedThrough) })
    }

    @Bean
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun orderQueryArchiveNodes(environment: Environment): OrderQueryArchiveNodes {
        val nodeProperties = readOrderQueryNodeProperties(environment)
        require(nodeProperties.size >= 2)
        val nodes = nodeProperties.map(::splitTradingSettings)
        require(nodes.all { it.resultDeliveryEnabled && it.configuration.archiveQueryEnabled })
        require(nodes.map { it.configuration.resultTopologySha256 }.distinct().size == 1) { "Archive 역할의 배치 설정이 다릅니다" }
        require(nodes.map { it.transport.driverDirectory }.distinct().size == nodes.size) { "Archive 멤버 드라이버 경로가 겹칩니다" }
        require(nodes.map { it.transport.clusterDirectory }.distinct().size == nodes.size) { "Archive 멤버 기록 경로가 겹칩니다" }
        val funds = nodes.filter { it.role == TradingServiceRole.FUNDS }
        val matching = nodes.filter { it.role == TradingServiceRole.MATCHING }
        require(funds.isNotEmpty() && matching.isNotEmpty()) { "자금·매칭 Archive 설정을 모두 지정해야 합니다" }
        return OrderQueryArchiveNodes(funds = funds, matching = matching)
    }
}

internal fun readOrderQueryNodeProperties(environment: Environment): List<Map<String, String>> {
    val configFiles =
        environment.getRequiredProperty("exchange.order-query.archive-node-configs").split(',').map { Path.of(it.trim()).normalize() }
    require(configFiles.size in 1..6 && configFiles.distinct().size == configFiles.size && configFiles.all(Path::isAbsolute))
    return configFiles.map { file ->
        val values = Properties()
        Files.newInputStream(file).use(values::load)
        values.stringPropertyNames().associateWith(values::getProperty)
    }
}

internal data class OrderQueryArchiveNodes(
    val funds: List<SplitTradingNodeSettings>,
    val matching: List<SplitTradingNodeSettings>,
) {
    fun openFundsSource(replayReuse: ArchiveReplayReuseMetrics? = null): AeronSplitArchiveSource =
        archiveSource(funds, replayReuse = replayReuse)

    fun openMatchingSource(protectedThrough: (() -> Long?)? = null): AeronSplitArchiveSource = archiveSource(matching, protectedThrough)

    private fun archiveSource(
        nodes: List<SplitTradingNodeSettings>,
        protectedThrough: (() -> Long?)? = null,
        replayReuse: ArchiveReplayReuseMetrics? = null,
    ): AeronSplitArchiveSource {
        val first = nodes.first()
        require(nodes.all { it.clusterId == first.clusterId && it.transport.members == first.transport.members })
        val memberIds = ClusterMember.parse(first.transport.members).map { it.id() }.toSet()
        require(nodes.size == memberIds.size && nodes.map { it.transport.memberId }.toSet() == memberIds) { "Archive 읽기에는 모든 멤버가 필요합니다" }
        val members =
            nodes.map { node ->
                val transport = node.transport
                SplitArchiveMember(transport.memberId, transport.driverDirectory, transport.clusterDirectory)
            }
        return AeronSplitArchiveSource(
            members,
            first.clusterId,
            first.configuration.resultTopologySha256,
            protectedThrough = protectedThrough,
            replayReuse = replayReuse,
        )
    }
}
