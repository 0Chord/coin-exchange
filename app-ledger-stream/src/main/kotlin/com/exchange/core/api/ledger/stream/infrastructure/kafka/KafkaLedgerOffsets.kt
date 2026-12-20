package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ListOffsetsOptions
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.IsolationLevel
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.Uuid
import java.time.Duration
import java.util.concurrent.ExecutionException

internal class KafkaLedgerOffsets(
    private val bootstrapServers: String,
    private val partition: TopicPartition,
) {
    /** 미완료 트랜잭션은 확정된 읽기 범위 밖에도 있으므로 재개 위치는 high watermark와 비교한다. */
    fun validate(
        saved: LedgerIngestionPosition?,
        nextOffset: Long?,
    ): KafkaStart {
        val settings =
            mapOf(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to METADATA_TIMEOUT_MS,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG to METADATA_TIMEOUT_MS,
            )
        val admin = Admin.create(settings)
        try {
            val clusterId = await(admin.describeCluster().clusterId())
            check(!clusterId.isNullOrBlank()) { "Kafka 클러스터 ID를 확인할 수 없습니다" }
            val descriptions = admin.describeTopics(listOf(partition.topic()))
            val topic = await(descriptions.topicNameValues().getValue(partition.topic()))
            check(topic.partitions().map { it.partition() } == listOf(partition.partition())) {
                "Kafka 원장 토픽에는 0번 파티션 하나가 필요합니다"
            }
            val topicId = topic.topicId()
            check(topicId != null && topicId != Uuid.ZERO_UUID) { "Kafka 원장 토픽 ID를 확인할 수 없습니다" }
            val source =
                LedgerIngestionSource(
                    clusterId = clusterId,
                    topic = topic.name(),
                    topicId = topicId.toString(),
                    partition = partition.partition(),
                )
            check(saved == null || saved.source == source) {
                "Kafka 원장 출처가 저장된 위치와 다릅니다. 저장 출처=${saved?.source}, 확인된 출처=$source"
            }

            val earliest = readOffset(admin, OffsetSpec.earliest())
            val highWatermark = readOffset(admin, OffsetSpec.latest())
            val offset = nextOffset ?: earliest
            check(offset in earliest..highWatermark) {
                "Kafka 원장 오프셋이 보관 범위에 없습니다. 오프셋=$nextOffset, 보관 범위=$earliest..$highWatermark"
            }
            return KafkaStart(source, offset)
        } finally {
            admin.close(Duration.ZERO)
        }
    }

    private fun readOffset(
        admin: Admin,
        spec: OffsetSpec,
    ): Long {
        val options = ListOffsetsOptions(IsolationLevel.READ_UNCOMMITTED)
        val result = admin.listOffsets(mapOf(partition to spec), options)
        return await(result.partitionResult(partition)).offset()
    }

    private fun <T> await(future: KafkaFuture<T>): T =
        try {
            future.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

    private companion object {
        const val METADATA_TIMEOUT_MS = 5_000
    }
}
