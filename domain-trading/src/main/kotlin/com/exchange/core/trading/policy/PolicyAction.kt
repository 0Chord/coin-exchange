package com.exchange.core.trading.policy

enum class PolicyAction {
    BEGIN,
    PART,
    SEAL,
    COMMIT,
    ABORT,
    STATUS,
    PROBE_MARKETS,
    LOCK_MARKETS,
    INSTALL_MARKETS,
    COMMIT_MARKETS,
    OPEN_MARKETS,
}
