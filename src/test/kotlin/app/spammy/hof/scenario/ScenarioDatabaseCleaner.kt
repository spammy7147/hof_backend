package app.spammy.hof.scenario

import java.sql.Connection
import javax.sql.DataSource

/**
 * 공유 Spring 컨텍스트의 H2 데이터베이스를 매 테스트 전에 Flyway 마이그레이션 직후 상태로 복원한다.
 *
 * `flyway_schema_history`는 보존하고, Flyway가 기본 시드 데이터를 적재한 테이블은 초기 스냅샷으로 복원하며,
 * 나머지 런타임 테이블은 `TRUNCATE TABLE ... RESTART IDENTITY`로 비운다.
 */
class ScenarioDatabaseCleaner(
    private val dataSource: DataSource,
) {
    private val lock = Any()
    private var initialized = false
    private var runtimeTables: List<String> = emptyList()
    private var seededTables: List<String> = emptyList()

    fun clean() = synchronized(lock) {
        dataSource.connection.use { connection ->
            val previousAutoCommit = connection.autoCommit
            connection.autoCommit = true
            try {
                if (!initialized) {
                    initializeSeedSnapshots(connection)
                    initialized = true
                }
                resetTables(connection)
            } finally {
                connection.autoCommit = previousAutoCommit
            }
        }
    }

    private fun initializeSeedSnapshots(connection: Connection) {
        val allTables = discoverUserTables(connection)
        val runtime = mutableListOf<String>()
        val seeded = mutableListOf<String>()

        connection.createStatement().use { statement ->
            statement.execute("CREATE SCHEMA IF NOT EXISTS $SEED_SCHEMA")
            for (table in allTables) {
                val count = statement.executeQuery("""SELECT COUNT(*) FROM "$table"""").use { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
                if (count > 0L) {
                    statement.execute("""DROP TABLE IF EXISTS $SEED_SCHEMA."$table"""")
                    statement.execute("""CREATE TABLE $SEED_SCHEMA."$table" AS SELECT * FROM "$table"""")
                    seeded += table
                } else {
                    runtime += table
                }
            }
        }

        runtimeTables = runtime
        seededTables = seeded
    }

    private fun resetTables(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("SET REFERENTIAL_INTEGRITY FALSE")
            try {
                for (table in runtimeTables) {
                    statement.execute("""TRUNCATE TABLE "$table" RESTART IDENTITY""")
                }
                for (table in seededTables) {
                    statement.execute("""DELETE FROM "$table"""")
                    statement.execute("""INSERT INTO "$table" SELECT * FROM $SEED_SCHEMA."$table"""")
                }
            } finally {
                statement.execute("SET REFERENTIAL_INTEGRITY TRUE")
            }
        }
    }

    private fun discoverUserTables(connection: Connection): List<String> {
        val tables = mutableListOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = CURRENT_SCHEMA()
                  AND UPPER(table_type) = 'BASE TABLE'
                  AND LOWER(table_name) <> 'flyway_schema_history'
                ORDER BY table_name
                """.trimIndent(),
            ).use { rs ->
                while (rs.next()) {
                    tables += rs.getString(1)
                }
            }
        }
        return tables
    }

    private companion object {
        const val SEED_SCHEMA = "_test_seed"
    }
}
