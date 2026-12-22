package com.exchange.core.api.trading.infrastructure.aeron.recording

import io.aeron.cluster.client.AeronCluster
import io.aeron.cluster.codecs.ClusterActionRequestDecoder
import io.aeron.cluster.codecs.MembershipChangeEventDecoder
import io.aeron.cluster.codecs.MessageHeaderDecoder
import io.aeron.cluster.codecs.NewLeadershipTermEventDecoder
import io.aeron.cluster.codecs.SessionCloseEventDecoder
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder
import io.aeron.cluster.codecs.SessionOpenEventDecoder
import io.aeron.cluster.codecs.TimerEventDecoder
import org.agrona.DirectBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

/** Parses only the current Cluster schema, preserving all application bytes, including its own header. */
object RecordedClusterFrameParser {
    fun parse(
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        position: Long,
    ): RecordedClusterFrame {
        require(offset >= 0 && length >= MessageHeaderDecoder.ENCODED_LENGTH && offset <= buffer.capacity() - length) {
            "잘린 Cluster header 또는 잘못된 offset/length"
        }
        val header = MessageHeaderDecoder().wrap(buffer, offset)
        require(header.schemaId() == MessageHeaderDecoder.SCHEMA_ID) { "미지원 Cluster schema=${header.schemaId()}" }
        require(header.version() == MessageHeaderDecoder.SCHEMA_VERSION) { "미지원 Cluster version=${header.version()}" }
        val body = offset + MessageHeaderDecoder.ENCODED_LENGTH
        val templateId = header.templateId()
        if (templateId == SessionMessageHeaderDecoder.TEMPLATE_ID) {
            require(header.blockLength() == SessionMessageHeaderDecoder.BLOCK_LENGTH) { "잘못된 session wrapper blockLength" }
            require(length >= AeronCluster.SESSION_HEADER_LENGTH) { "잘린 session wrapper" }
            val session = SessionMessageHeaderDecoder().wrap(buffer, body, header.blockLength(), header.version())
            val bytes = ByteArray(length - AeronCluster.SESSION_HEADER_LENGTH)
            buffer.getBytes(offset + AeronCluster.SESSION_HEADER_LENGTH, bytes)
            return RecordedApplicationFrame(bytes, position, session.leadershipTermId(), session.clusterSessionId(), session.timestamp())
        }
        val blockLength =
            when (templateId) {
                SessionOpenEventDecoder.TEMPLATE_ID -> SessionOpenEventDecoder.BLOCK_LENGTH
                SessionCloseEventDecoder.TEMPLATE_ID -> SessionCloseEventDecoder.BLOCK_LENGTH
                TimerEventDecoder.TEMPLATE_ID -> TimerEventDecoder.BLOCK_LENGTH
                ClusterActionRequestDecoder.TEMPLATE_ID -> ClusterActionRequestDecoder.BLOCK_LENGTH
                NewLeadershipTermEventDecoder.TEMPLATE_ID -> NewLeadershipTermEventDecoder.BLOCK_LENGTH
                MembershipChangeEventDecoder.TEMPLATE_ID -> MembershipChangeEventDecoder.BLOCK_LENGTH
                else -> error("미지원 Cluster template=$templateId")
            }
        require(header.blockLength() == blockLength && length >= MessageHeaderDecoder.ENCODED_LENGTH + blockLength) {
            "잘린 control wrapper template=$templateId"
        }
        var cursor = MessageHeaderDecoder.ENCODED_LENGTH + blockLength
        val variableFields =
            when (templateId) {
                SessionOpenEventDecoder.TEMPLATE_ID -> 2
                MembershipChangeEventDecoder.TEMPLATE_ID -> 1
                else -> 0
            }
        repeat(variableFields) {
            require(cursor <= length - Int.SIZE_BYTES) { "잘린 control variable header template=$templateId" }
            val fieldLength = buffer.getInt(offset + cursor, LITTLE_ENDIAN).toLong() and 0xffff_ffffL
            cursor += Int.SIZE_BYTES
            require(fieldLength <= (length - cursor).toLong()) { "잘린 control variable body template=$templateId" }
            cursor += fieldLength.toInt()
        }
        require(cursor == length) { "해석되지 않은 control trailing bytes template=$templateId" }
        if (templateId == NewLeadershipTermEventDecoder.TEMPLATE_ID) {
            val term = NewLeadershipTermEventDecoder().wrap(buffer, body, header.blockLength(), header.version())
            val change =
                RecordedLeadershipChange(
                    basePosition = term.termBaseLogPosition(),
                    endPosition = term.logPosition(),
                    leaderMemberId = term.leaderMemberId(),
                    logSessionId = term.logSessionId(),
                    timeUnit = term.timeUnit(),
                )
            return RecordedControlFrame(templateId, position, term.leadershipTermId(), change)
        }
        return RecordedControlFrame(templateId, position, buffer.getLong(body, LITTLE_ENDIAN))
    }
}
