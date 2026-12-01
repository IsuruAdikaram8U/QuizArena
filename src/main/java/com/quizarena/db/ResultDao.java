package com.quizarena.db;

import com.quizarena.quiz.ResultSnapshot;
import java.sql.SQLException;

@FunctionalInterface
public interface ResultDao {
    /** Checks that a quiz using buzzer penalties can persist scores below zero. */
    default void requireSignedScores() throws SQLException { }

    /** Must commit all session/results changes atomically before returning. */
    void save(ResultSnapshot snapshot) throws SQLException;
}
