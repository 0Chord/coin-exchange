package com.exchange.architecture.fixtures.packagedirection.orders

import com.exchange.architecture.fixtures.packagedirection.ledger.application.ReadLedger
import com.exchange.architecture.fixtures.packagedirection.ledger.application.ReadLedgerImpl
import com.exchange.architecture.fixtures.packagedirection.ledger.application.model.Entry
import com.exchange.architecture.fixtures.packagedirection.ledger.application.port.Journal
import com.exchange.architecture.fixtures.packagedirection.ledger.infrastructure.SqlJournal

class OrderReader(
    val query: ReadLedger,
    val record: Entry,
    val journal: Journal,
    val implementation: ReadLedgerImpl,
    val sql: SqlJournal,
)
