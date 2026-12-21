package io.github.sidchi.payments.idempotency.postgres

import javax.sql.DataSource

/**
 * The `payment_retry_jobs` DDL used by [PostgresRetryJobStore].
 *
 * Production deployments should apply [MIGRATION_RESOURCE] with their migration tool (it is named for Flyway and
 * works on the classpath as-is). [create] runs the same idempotent DDL directly, for tests and quick starts.
 */
public object PostgresRetrySchema {
    /** Classpath location of the migration, relative to the classpath root. */
    public const val MIGRATION_RESOURCE: String = "db/migration/V2__create_payment_retry_jobs.sql"

    /** The migration SQL. */
    public val ddl: String by lazy {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(MIGRATION_RESOURCE)) {
            "Missing classpath resource $MIGRATION_RESOURCE"
        }
        stream.bufferedReader().use { it.readText() }
    }

    /** Creates the table and indexes if they do not exist. Safe to call repeatedly. */
    public fun create(dataSource: DataSource) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(ddl) }
        }
    }
}
