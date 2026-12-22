package com.exchange.core.ledger.reconciliation

/** 비교 대상이 없는 EMPTY와 검사를 끝내지 못한 UNAVAILABLE을 구분한다. */
enum class ReconciliationStatus { MATCHED, MISMATCHED, UNAVAILABLE, EMPTY }
