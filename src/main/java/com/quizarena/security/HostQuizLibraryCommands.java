package com.quizarena.security;

import com.quizarena.db.JdbcHostQuizLibrary;
import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.quiz.QuizDraft;
import com.quizarena.quiz.QuizException;
import com.quizarena.security.tls.AuthenticatedTlsCommandHandler;
import com.quizarena.security.tls.TlsSessionContext;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Map;

import static com.quizarena.protocol.MessageTypes.*;

/** Routes quiz library operations after TLS authentication, alongside the room coordinator. */
final class HostQuizLibraryCommands implements AuthenticatedTlsCommandHandler {
    private static final System.Logger LOG = System.getLogger(HostQuizLibraryCommands.class.getName());
    private static final String MAX_UNSIGNED_ID = "18446744073709551615";
    private final JdbcHostQuizLibrary library;
    private final AuthenticatedTlsCommandHandler roomCommands;

    HostQuizLibraryCommands(JdbcHostQuizLibrary library, AuthenticatedTlsCommandHandler roomCommands) {
        this.library = library;
        this.roomCommands = roomCommands;
    }

    @Override
    public void handle(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) throws Exception {
        String resultType = switch (request.type()) {
            case CREATE_QUIZ -> CREATE_QUIZ_RESULT;
            case LIST_QUIZZES -> LIST_QUIZZES_RESULT;
            case LIST_QUIZ_QUESTIONS -> LIST_QUIZ_QUESTIONS_RESULT;
            case GET_QUIZ_QUESTION -> GET_QUIZ_QUESTION_RESULT;
            case UPDATE_QUIZ_QUESTION -> UPDATE_QUIZ_QUESTION_RESULT;
            case SAVE_BANK_QUESTION -> SAVE_BANK_QUESTION_RESULT;
            case LIST_BANK_QUESTIONS -> LIST_BANK_QUESTIONS_RESULT;
            case GET_BANK_QUESTION -> GET_BANK_QUESTION_RESULT;
            case DELETE_BANK_QUESTION -> DELETE_BANK_QUESTION_RESULT;
            default -> null;
        };
        if (resultType == null) {
            roomCommands.handle(request, session, host);
            return;
        }
        try {
            if (request.roomCode() != null) throw new IllegalArgumentException("Quiz library commands do not take a room code.");
            var payload = switch (request.type()) {
                case CREATE_QUIZ -> quizPayload(library.save(host.id(), QuizDraft.fromPayload(request.payload())));
                case LIST_QUIZZES -> quizPage(host.id(), request.payload().getOrDefault("after", "0"));
                case LIST_QUIZ_QUESTIONS -> questionPage(host.id(), request.payload());
                case GET_QUIZ_QUESTION -> questionDetails(host.id(), request.payload(), false);
                case UPDATE_QUIZ_QUESTION -> questionDetails(host.id(), request.payload(), true);
                case SAVE_BANK_QUESTION, GET_BANK_QUESTION ->
                        bankDetails(host.id(), request.payload(), SAVE_BANK_QUESTION.equals(request.type()));
                case LIST_BANK_QUESTIONS -> bankPage(host.id(), request.payload().getOrDefault("after", "0"));
                case DELETE_BANK_QUESTION -> deleteBankQuestion(host.id(), request.payload());
                default -> throw new IllegalStateException("Unexpected quiz library command");
            };
            session.send(new ProtocolMessage(resultType, request.requestId(), null, "OK", null, payload));
        } catch (QuizException failure) {
            error(session, request, resultType, failure.code(), failure.getMessage());
        } catch (IllegalArgumentException failure) {
            error(session, request, resultType, "BAD_REQUEST", failure.getMessage());
        } catch (SQLException failure) {
            LOG.log(System.Logger.Level.ERROR, "Quiz library database operation failed", failure);
            error(session, request, resultType, "INTERNAL_ERROR", "The server could not access the quiz library.");
        } catch (RuntimeException failure) {
            LOG.log(System.Logger.Level.ERROR, "Quiz library command failed: " + request.type(), failure);
            error(session, request, resultType, "INTERNAL_ERROR", "The server could not complete the request.");
        }
    }

    private Map<String, Object> deleteBankQuestion(long hostId, Map<String, Object> payload) throws SQLException {
        String id = unsignedId(payload.get("questionId"), false);
        if (!library.deleteBankQuestion(hostId, id)) {
            throw new QuizException("QUESTION_NOT_FOUND", "This saved question is no longer available.");
        }
        return Map.of("questionId", id);
    }

    private Map<String, Object> bankDetails(long hostId, Map<String, Object> payload, boolean save)
            throws SQLException {
        String id = payload.containsKey("questionId") ? unsignedId(payload.get("questionId"), false) : null;
        if (save) {
            var draft = QuizDraft.QuestionDraft.fromPayload(payload.get("question"));
            String saved = library.saveBankQuestion(hostId, id, draft);
            if (saved != null) return Map.of("questionId", saved);
        } else {
            var question = library.bankQuestion(hostId, unsignedId(id, false));
            if (question != null) return Map.of("questionId", id, "question", question.payload());
        }
        throw new QuizException("QUESTION_NOT_FOUND", "This saved question is no longer available.");
    }

    private Map<String, Object> bankPage(long hostId, Object after) throws SQLException {
        var rows = library.bankQuestions(hostId, unsignedId(after, true));
        int size = Math.min(rows.size(), JdbcHostQuizLibrary.QUESTION_PAGE_SIZE);
        var items = rows.subList(0, size).stream()
                .map(row -> Map.of("questionId", row.id(), "preview", row.preview())).toList();
        return Map.of("items", items, "nextAfter", rows.size() > size ? rows.get(size - 1).id() : "");
    }

    private Map<String, Object> questionDetails(long hostId, Map<String, Object> payload, boolean update)
            throws SQLException {
        String quizId = unsignedId(payload.get("quizId"), false);
        String questionId = unsignedId(payload.get("questionId"), false);
        var question = update ? QuizDraft.QuestionDraft.fromPayload(payload.get("question"))
                : library.question(hostId, quizId, questionId);
        if (question == null || (update && !library.updateQuestion(hostId, quizId, questionId, question))) {
            throw new QuizException("QUESTION_NOT_FOUND", "Select an available question from your quiz.");
        }
        return update ? Map.of("quizId", quizId, "questionId", questionId)
                : Map.of("quizId", quizId, "questionId", questionId, "question", question.payload());
    }

    private Map<String, Object> quizPage(long hostId, Object after) throws SQLException {
        var rows = library.quizzes(hostId, unsignedId(after, true));
        int size = Math.min(rows.size(), JdbcHostQuizLibrary.QUIZ_PAGE_SIZE);
        var items = rows.subList(0, size).stream().map(HostQuizLibraryCommands::quizPayload).toList();
        return Map.of("items", items, "nextAfter", rows.size() > size ? rows.get(size - 1).id() : "");
    }

    private Map<String, Object> questionPage(long hostId, Map<String, Object> payload) throws SQLException {
        String quizId = unsignedId(payload.get("quizId"), false);
        String after = unsignedId(payload.getOrDefault("after", "0"), true);
        if (after.length() > 3 || Integer.parseInt(after) > QuizDraft.MAX_QUESTIONS) {
            throw new IllegalArgumentException("Invalid question cursor.");
        }
        var rows = library.questions(hostId, quizId, Integer.parseInt(after));
        int size = Math.min(rows.size(), JdbcHostQuizLibrary.QUESTION_PAGE_SIZE);
        var items = rows.subList(0, size).stream().map(row -> Map.of(
                "questionId", row.id(), "order", row.order(), "preview", row.preview())).toList();
        return Map.of("items", items, "nextAfter", rows.size() > size ? Integer.toString(rows.get(size - 1).order()) : "");
    }

    private static Map<String, Object> quizPayload(JdbcHostQuizLibrary.SavedQuiz quiz) {
        return Map.of("quizId", quiz.id(), "title", quiz.title(), "category", quiz.category());
    }

    private static String unsignedId(Object value, boolean allowZero) {
        if (allowZero && "0".equals(value)) return "0";
        if (value instanceof String id && id.matches("[1-9][0-9]{0,19}")
                && (id.length() < 20 || id.compareTo(MAX_UNSIGNED_ID) <= 0)) return id;
        throw new IllegalArgumentException("Invalid quiz ID or catalog cursor.");
    }

    private static void error(TlsSessionContext session, ProtocolMessage request, String type, String code, String message)
            throws IOException {
        session.send(new ProtocolMessage(type, request.requestId(), request.roomCode(),
                "ERROR", code, Map.of("message", message == null ? "Request rejected" : message)));
    }
}
