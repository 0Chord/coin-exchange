package com.exchange.core.api.ledger.stream.application.port

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationMode
import com.exchange.core.trading.request.topology.ClusterLineage

interface LedgerPublicationSource {
    val lineage: ClusterLineage
    val mode: LedgerPublicationMode

    /** 발행 권한을 획득한 세대마다 새 입력을 연다. */
    fun open(): LedgerPublicationInput
}
