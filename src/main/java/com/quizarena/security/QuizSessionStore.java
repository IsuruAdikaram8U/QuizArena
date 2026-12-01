package com.quizarena.security;

import java.sql.SQLException;

public interface QuizSessionStore {
    long create(long hostId, String roomCode) throws SQLException;

    default void markRunning(long hostId, long sessionId, String quizId) throws SQLException {
    }

    void close(long hostId, long sessionId) throws SQLException;
}
