package com.quizarena.security;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/** Persists the room lifecycle alongside the in-memory room. */
public final class JdbcQuizSessionStore implements QuizSessionStore {
    private final DataSource source;

    public JdbcQuizSessionStore(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override public long create(long hostId, String roomCode) throws SQLException {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("""
                     INSERT INTO quiz_sessions (room_code, host_id, status)
                     VALUES (?, ?, 'LOBBY')
                     """, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, roomCode);
            statement.setLong(2, hostId);
            statement.setQueryTimeout(10);
            if (statement.executeUpdate() != 1) throw new SQLException("Session was not created");
            try (var keys = statement.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("Session ID was not returned");
                return keys.getLong(1);
            }
        }
    }

    @Override public void markRunning(long hostId, long sessionId, String quizId) throws SQLException {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("""
                     UPDATE quiz_sessions
                     SET status = 'RUNNING',
                         quiz_id = COALESCE(quiz_id, ?),
                         started_at = COALESCE(started_at, CURRENT_TIMESTAMP(3))
                     WHERE id = ? AND host_id = ? AND status = 'LOBBY'
                     """)) {
            statement.setString(1, quizId);
            statement.setLong(2, sessionId);
            statement.setLong(3, hostId);
            statement.setQueryTimeout(10);
            statement.executeUpdate();
        }
    }

    @Override public void close(long hostId, long sessionId) throws SQLException {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("""
                     UPDATE quiz_sessions
                     SET status = 'CLOSED',
                         ended_at = CASE WHEN started_at IS NOT NULL
                             THEN COALESCE(ended_at, GREATEST(started_at, CURRENT_TIMESTAMP(3)))
                             ELSE ended_at END
                     WHERE id = ? AND host_id = ? AND status IN ('LOBBY', 'RUNNING')
                     """)) {
            statement.setLong(1, sessionId);
            statement.setLong(2, hostId);
            statement.setQueryTimeout(10);
            statement.executeUpdate();
        }
    }
}
