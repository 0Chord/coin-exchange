package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.PolicyConflict
import com.exchange.core.api.market.application.port.PolicyConfigurationPlanner
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

internal class PolicyTransaction(
    private val connection: Connection,
    val venue: String,
    val lineage: String,
    val planner: PolicyConfigurationPlanner?,
) {
    private fun bind(
        sql: String,
        args: Array<out Any?>,
    ): PreparedStatement =
        connection.prepareStatement(sql).apply {
            setString(1, venue)
            args.forEachIndexed { index, value -> setObject(index + 2, value) }
        }

    fun write(
        sql: String,
        vararg args: Any?,
    ): Int = bind(sql, args).use { it.executeUpdate() }

    fun <T> one(
        sql: String,
        vararg args: Any?,
        read: (ResultSet) -> T,
    ): T? =
        bind(sql, args).use { query ->
            query.executeQuery().use { rows ->
                if (!rows.next()) null else read(rows).also { check(!rows.next()) }
            }
        }

    fun <T> many(
        sql: String,
        vararg args: Any?,
        read: (ResultSet) -> T,
    ): List<T> =
        bind(sql, args).use { query ->
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(read(rows)) }
            }
        }

    fun batch(
        sql: String,
        rows: List<List<Any?>>,
    ) {
        if (rows.isEmpty()) return
        connection.prepareStatement(sql).use { query ->
            rows.forEach { row ->
                query.setString(1, venue)
                row.forEachIndexed { index, value -> query.setObject(index + 2, value) }
                query.addBatch()
            }
            query.executeBatch()
        }
    }
}

internal fun ensurePolicy(
    condition: Boolean,
    code: String,
) {
    if (!condition) throw PolicyConflict(code)
}
