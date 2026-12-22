package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.PolicyConflict
import com.exchange.core.api.market.application.model.PolicyUnavailable
import com.exchange.core.api.market.application.port.PolicyConfigurationPlanner
import java.sql.SQLException

internal class PolicyDatabase(
    private val database: MarketConfigurationDatabaseSettings,
    private val venue: String,
    private val lineage: String,
    private val planner: PolicyConfigurationPlanner?,
) {
    fun <T> transaction(operation: PolicyTransaction.() -> T): T =
        try {
            database.connect().use { connection ->
                connection.autoCommit = false
                try {
                    connection.createStatement().use { it.execute("set local search_path = trading_policy, pg_catalog") }
                    val result = PolicyTransaction(connection, venue, lineage, planner).operation()
                    connection.commit()
                    result
                } catch (error: Throwable) {
                    try {
                        connection.rollback()
                    } catch (rollback: SQLException) {
                        error.addSuppressed(rollback)
                    }
                    throw error
                }
            }
        } catch (error: SQLException) {
            if (error.sqlState == "23505") throw PolicyConflict("DUPLICATE_POLICY_KEY")
            throw PolicyUnavailable(error)
        }
}
