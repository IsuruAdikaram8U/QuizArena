package com.quizarena.db;

import com.quizarena.quiz.QuizDraft;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Stores complete authored quizzes and reads the signed-in host's quiz catalog. */
public final class JdbcHostQuizLibrary {
    // Page sizes leave room for UTF-8 and JSON escaping within the 16 KiB protocol frame.
    public static final int QUIZ_PAGE_SIZE = 8;
    public static final int QUESTION_PAGE_SIZE = 20;

    public record SavedQuiz(String id, String title, String category) { }
    public record QuestionChoice(String id, int order, String preview) { }
    public record BankQuestion(String id, String preview) { }

    private final DataSource source;

    public JdbcHostQuizLibrary(DataSource source) {
        this.source = source;
    }

    public String saveBankQuestion(long hostId, String id, QuizDraft.QuestionDraft question) throws SQLException {
        if (id == null) {
            try (var connection = source.getConnection();
                 var insert = connection.prepareStatement("""
                         INSERT INTO question_bank (question_text, option_a, option_b, option_c, option_d,
                             correct_option, points, duration_seconds, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                         """, Statement.RETURN_GENERATED_KEYS)) {
                bindQuestion(insert, 1, question);
                insert.setLong(9, hostId);
                insert.setQueryTimeout(10);
                if (insert.executeUpdate() != 1) throw new SQLException("Question was not saved");
                try (var ids = insert.getGeneratedKeys()) {
                    if (!ids.next()) throw new SQLException("Question ID was not returned");
                    return ids.getString(1);
                }
            }
        }
        try (var connection = source.getConnection();
             var update = connection.prepareStatement("""
                     UPDATE question_bank SET question_text = ?, option_a = ?, option_b = ?, option_c = ?,
                         option_d = ?, correct_option = ?, points = ?, duration_seconds = ?
                     WHERE created_by = ? AND id = CAST(? AS UNSIGNED)
                     """)) {
            bindQuestion(update, 1, question);
            update.setLong(9, hostId);
            update.setString(10, id);
            update.setQueryTimeout(10);
            if (update.executeUpdate() == 1) return id;
        }
        return question.equals(bankQuestion(hostId, id)) ? id : null;
    }

    public List<BankQuestion> bankQuestions(long hostId, String after) throws SQLException {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT id, LEFT(question_text, 80) FROM question_bank
                     WHERE created_by = ? AND id > CAST(? AS UNSIGNED) ORDER BY id LIMIT ?
                     """)) {
            query.setLong(1, hostId);
            query.setString(2, after);
            query.setInt(3, QUESTION_PAGE_SIZE + 1);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                var result = new ArrayList<BankQuestion>();
                while (rows.next()) result.add(new BankQuestion(rows.getString(1), rows.getString(2)));
                return result;
            }
        }
    }

    public QuizDraft.QuestionDraft bankQuestion(long hostId, String id) throws SQLException {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT question_text, option_a, option_b, option_c, option_d, correct_option, points, duration_seconds
                     FROM question_bank WHERE created_by = ? AND id = CAST(? AS UNSIGNED)
                     """)) {
            query.setLong(1, hostId);
            query.setString(2, id);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                return rows.next() ? readDraft(rows) : null;
            }
        }
    }

    public boolean deleteBankQuestion(long hostId, String id) throws SQLException {
        try (var connection = source.getConnection();
             var delete = connection.prepareStatement("""
                     DELETE FROM question_bank WHERE created_by = ? AND id = CAST(? AS UNSIGNED)
                     """)) {
            delete.setLong(1, hostId);
            delete.setString(2, id);
            delete.setQueryTimeout(10);
            return delete.executeUpdate() == 1;
        }
    }

    public SavedQuiz save(long hostId, QuizDraft quiz) throws SQLException {
        try (var connection = source.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String id = insertQuiz(connection, hostId, quiz);
                insertQuestions(connection, id, quiz.questions());
                connection.commit();
                return new SavedQuiz(id, quiz.title(), quiz.category());
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        }
    }

    public List<SavedQuiz> quizzes(long hostId, String after) throws SQLException {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT id, title, category FROM quizzes WHERE created_by = ? AND id > CAST(? AS UNSIGNED)
                     ORDER BY id LIMIT ?
                     """)) {
            query.setLong(1, hostId);
            query.setString(2, after);
            query.setInt(3, QUIZ_PAGE_SIZE + 1);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                var result = new ArrayList<SavedQuiz>();
                while (rows.next()) result.add(new SavedQuiz(rows.getString(1), rows.getString(2), rows.getString(3)));
                return result;
            }
        }
    }

    public List<QuestionChoice> questions(long hostId, String quizId, int after) throws SQLException {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT q.id, q.question_order, LEFT(q.question_text, 80)
                     FROM questions q JOIN quizzes z ON z.id = q.quiz_id
                     WHERE z.created_by = ? AND z.id = CAST(? AS UNSIGNED) AND q.question_order > ?
                     ORDER BY q.question_order LIMIT ?
                     """)) {
            query.setLong(1, hostId);
            query.setString(2, quizId);
            query.setInt(3, after);
            query.setInt(4, QUESTION_PAGE_SIZE + 1);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                var result = new ArrayList<QuestionChoice>();
                while (rows.next()) result.add(new QuestionChoice(rows.getString(1), rows.getInt(2), rows.getString(3)));
                return result;
            }
        }
    }

    public QuizDraft.QuestionDraft question(long hostId, String quizId, String questionId) throws SQLException {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT q.question_text, q.option_a, q.option_b, q.option_c, q.option_d,
                            q.correct_option, q.points, q.duration_seconds
                     FROM questions q JOIN quizzes z ON z.id = q.quiz_id
                     WHERE z.created_by = ? AND z.id = CAST(? AS UNSIGNED) AND q.id = CAST(? AS UNSIGNED)
                     """)) {
            query.setLong(1, hostId);
            query.setString(2, quizId);
            query.setString(3, questionId);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                return readDraft(rows);
            }
        }
    }

    private static QuizDraft.QuestionDraft readDraft(java.sql.ResultSet row) throws SQLException {
        return new QuizDraft.QuestionDraft(row.getString(1), Map.of(
                "A", row.getString(2), "B", row.getString(3), "C", row.getString(4), "D", row.getString(5)),
                row.getString(6), row.getInt(7), row.getInt(8));
    }

    public boolean updateQuestion(long hostId, String quizId, String questionId,
                                  QuizDraft.QuestionDraft question) throws SQLException {
        try (var connection = source.getConnection();
             var update = connection.prepareStatement("""
                     UPDATE questions q JOIN quizzes z ON z.id = q.quiz_id
                     SET q.question_text = ?, q.option_a = ?, q.option_b = ?, q.option_c = ?, q.option_d = ?,
                         q.correct_option = ?, q.points = ?, q.duration_seconds = ?
                     WHERE z.created_by = ? AND z.id = CAST(? AS UNSIGNED) AND q.id = CAST(? AS UNSIGNED)
                     """)) {
            bindQuestion(update, 1, question);
            update.setLong(9, hostId);
            update.setString(10, quizId);
            update.setString(11, questionId);
            update.setQueryTimeout(10);
            if (update.executeUpdate() == 1) return true;
        }
        // Clients using affected-row counts can report zero when saving identical values.
        return question.equals(question(hostId, quizId, questionId));
    }

    private static String insertQuiz(Connection connection, long hostId, QuizDraft quiz) throws SQLException {
        try (var insert = connection.prepareStatement(
                "INSERT INTO quizzes (title, category, created_by) VALUES (?, ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, quiz.title());
            insert.setString(2, quiz.category());
            insert.setLong(3, hostId);
            insert.setQueryTimeout(10);
            if (insert.executeUpdate() != 1) throw new SQLException("Quiz was not created");
            try (var keys = insert.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("Quiz ID was not returned");
                return keys.getString(1);
            }
        }
    }

    private static void insertQuestions(Connection connection, String quizId,
                                        List<QuizDraft.QuestionDraft> questions) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO questions (quiz_id, question_order, question_text, option_a, option_b, option_c,
                    option_d, correct_option, points, duration_seconds) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setQueryTimeout(10);
            int order = 0;
            for (var question : questions) {
                insert.setString(1, quizId);
                insert.setInt(2, ++order);
                bindQuestion(insert, 3, question);
                insert.addBatch();
            }
            int[] counts = insert.executeBatch();
            for (int count : counts) {
                if (count == Statement.EXECUTE_FAILED) {
                    throw new SQLException("Batch question insert failed");
                }
            }
        }
    }

    private static void bindQuestion(PreparedStatement statement, int start,
                                     QuizDraft.QuestionDraft question) throws SQLException {
        statement.setString(start++, question.text());
        for (String option : QuizDraft.OPTION_IDS) {
            statement.setString(start++, question.options().get(option));
        }
        statement.setString(start++, question.correctOption());
        statement.setInt(start++, question.points());
        statement.setInt(start, question.durationSeconds());
    }
}
