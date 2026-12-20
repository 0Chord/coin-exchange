package com.exchange.core.api.trading.infrastructure.codec.order

/** 요청 버전이 허용한 응답만 보낸다. 이전 클라이언트에는 정책이 붙은 영수증을 건별로 보낸다. */
internal enum class AdmissionBatchFormat(
    val requestVersion: Int,
    val replyVersion: Int? = null,
    val progress: Boolean = false,
    val policy: Boolean = false,
    val compactRequestVersion: Int? = null,
) {
    SINGLE_REPLIES(0x5102),
    ACCEPTED(0x5202, 0x7202),
    PROGRESS(0x5302, 0x7302, progress = true, compactRequestVersion = 0x5402),
    POLICY_ACCEPTED(0x5502, 0x7502, policy = true),
    POLICY_PROGRESS(0x5602, 0x7602, progress = true, policy = true, compactRequestVersion = 0x5702),
    ;

    companion object {
        fun batch(
            progress: Boolean,
            policy: Boolean,
        ): AdmissionBatchFormat =
            when {
                policy && progress -> POLICY_PROGRESS
                policy -> POLICY_ACCEPTED
                progress -> PROGRESS
                else -> ACCEPTED
            }

        fun fromRequest(version: Int): AdmissionBatchFormat? =
            entries.firstOrNull { it.requestVersion == version || it.compactRequestVersion == version }

        fun fromReply(version: Int): AdmissionBatchFormat? = entries.firstOrNull { it.replyVersion == version }
    }
}
