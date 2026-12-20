package com.exchange.core.api.trading.infrastructure.aeron.archive

import java.nio.file.Path

data class SplitArchiveMember(
    val memberId: Int,
    val driverDirectory: String,
    val clusterDirectory: Path,
) {
    init {
        require(memberId >= 0 && driverDirectory.isNotBlank())
        require(Path.of(driverDirectory).isAbsolute && clusterDirectory.isAbsolute)
    }
}
