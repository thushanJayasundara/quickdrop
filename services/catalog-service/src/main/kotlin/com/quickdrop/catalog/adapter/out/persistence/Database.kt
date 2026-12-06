package com.quickdrop.catalog.adapter.out.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import java.sql.Connection
import javax.sql.DataSource

/**
 * Connection pool + migrations + a tiny transaction helper (copied from replenishment-service:
 * no shared libraries between services, golden rule 8). Plain JDBC on purpose: every SQL
 * statement is visible, nothing happens behind your back.
 */
class Database(val dataSource: DataSource) {

    companion object {
        fun connect(url: String, user: String, password: String, maxPoolSize: Int = 10): Database {
            val config = HikariConfig().apply {
                jdbcUrl = url
                username = user
                this.password = password
                maximumPoolSize = maxPoolSize
                poolName = "catalog"
            }
            return Database(HikariDataSource(config))
        }
    }

    /** Runs the SQL files in src/main/resources/db/migration. */
    fun migrate() {
        Flyway.configure().dataSource(dataSource).load().migrate()
    }

    /** Runs [block] in one transaction: commit if it returns, roll back if it throws. */
    fun <T> transaction(block: (Connection) -> T): T =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val result = block(c)
                c.commit()
                result
            } catch (e: Throwable) {
                c.rollback()
                throw e
            }
        }

    /** A single read, no transaction needed. */
    fun <T> read(block: (Connection) -> T): T = dataSource.connection.use(block)

    fun close() {
        (dataSource as? HikariDataSource)?.close()
    }
}
