package com.exchange.core.trading.request.topology

data class PolicyStamp(
    val configurationVersion: Long,
    val policyVersion: Long,
    val marketRevision: Long,
    val memberRevision: Long,
    val tierId: String,
    val assigned: Boolean,
    val scheduleId: String,
    val releaseHash: String,
    val configurationHash: String,
    val termsHash: String,
) {
    init {
        require(configurationVersion > 0 && marketRevision in 1..policyVersion)
        require(memberRevision >= 0 && (!assigned || memberRevision > 0))
        require(tierId.isNotBlank() && tierId.length <= 64)
        require(scheduleId.isNotBlank() && scheduleId.length <= 64)
        require(isDigest(releaseHash) && isDigest(configurationHash) && isDigest(termsHash))
    }

    private fun isDigest(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
}
