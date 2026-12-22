package com.exchange.core.api.ledger.stream.application.port

class LedgerIngestionPositionChangedException : RuntimeException("Kafka 원장 저장 위치가 변경됐다")
