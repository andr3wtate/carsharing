package ru.carsharing;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

final class PostgresLocks {

    private PostgresLocks() {
    }

    static int hold(Connection connection, String sql, long... ids) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < ids.length; index++) {
                statement.setLong(index + 1, ids[index]);
            }
            try (var row = statement.executeQuery()) {
                for (long id : ids) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(id);
                }
            }
        }
        try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT pg_backend_pid()")) {
            row.next();
            return row.getInt(1);
        }
    }

    static void awaitWaiters(JdbcTemplate jdbc, int holder, int expected) {
        await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            Integer waiters = jdbc.queryForObject("""
                    WITH RECURSIVE waits(pid) AS (
                        SELECT ?::int
                        UNION
                        SELECT activity.pid FROM pg_stat_activity activity
                        JOIN waits ON waits.pid = ANY(pg_blocking_pids(activity.pid))
                        WHERE activity.datname = current_database()
                    )
                    SELECT (count(*) - 1)::int FROM waits
                    """, Integer.class, holder);
            assertThat(waiters).isEqualTo(expected);
        });
    }
}
