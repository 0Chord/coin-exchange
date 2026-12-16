package com.exchange.core.api.trading.infrastructure.aeron.transport

/** Driver는 노드가 소유한다. 이 연결이 별도의 Driver나 기록 경로를 만들지 않는다. */
data class SplitOrderDeliveryEndpoint(
    val driverDirectory: String,
    val ingressEndpoints: String,
    val egressEndpoint: String,
    val clusterId: Int,
    val inputContractVersion: Int = 1,
) {
    init {
        require(driverDirectory.isNotBlank() && ingressEndpoints.isNotBlank() && egressEndpoint.isNotBlank())
        require(clusterId >= 0 && inputContractVersion in 1..2)
    }
}
