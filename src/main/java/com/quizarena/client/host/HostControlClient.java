package com.quizarena.client.host;

import com.quizarena.protocol.MessageCodec;
import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.quiz.QuizDraft;
import com.quizarena.quiz.QuizState;
import com.quizarena.security.tls.TlsFrameReader;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.quizarena.protocol.MessageTypes.*;

/** One authenticated TLS host session. The controller serializes calls on its network worker. */
final class HostControlClient implements AutoCloseable {
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int REPLY_TIMEOUT_MS = 20_000;

    record Endpoint(String host, int port) { }
    record Identity(String id, String name) { }
    record QuestionChoice(String id, String preview) {
        @Override public String toString() {
            return preview.replace('\n', ' ').replace('\r', ' ');
        }
    }
    record PlayerInfo(String id, String name) { }
    record PendingJoinInfo(String requestId, String playerName) { }
    record Standing(int rank, String playerName, int score) { }

    record RoomActivity(
            QuizState state,
            boolean hasQuestions,
            String pollId,
            Map<?, ?> counts,
            String pollQuestion,
            Map<String, String> pollOptions,
            long remainingMs,
            int answeredCount,
            int participantCount,
            String buzzerWinnerName,
            List<PlayerInfo> players,
            List<PendingJoinInfo> pendingJoins,
            List<Standing> leaderboard
    ) { }

    static final class Rejected extends Exception {
        private final String code;

        Rejected(String code, String message) {
            super(message);
            this.code = code;
        }

        String code() { return code; }
    }

    private SSLSocket socket;
    private TlsFrameReader frames;
    private long nextRequestId;
    private boolean closed;

    Identity login(Endpoint endpoint, Path certificate, String username, char[] password)
            throws IOException, GeneralSecurityException, Rejected {
        SSLSocket connection = (SSLSocket) trust(certificate).getSocketFactory().createSocket();
        try {
            synchronized (this) {
                if (closed || socket != null) throw new IOException("The host connection is unavailable.");
                socket = connection;
            }
            connection.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), CONNECT_TIMEOUT_MS);
            connection.setSoTimeout(REPLY_TIMEOUT_MS);
            var parameters = connection.getSSLParameters();
            parameters.setProtocols(new String[]{"TLSv1.3"});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            connection.setSSLParameters(parameters);
            connection.startHandshake();
            frames = new TlsFrameReader(new BufferedInputStream(connection.getInputStream()));
            var reply = exchange(HOST_LOGIN, HOST_LOGIN_RESULT, null,
                    Map.of("username", username, "password", new String(password)));
            return new Identity(requiredText(reply, "hostId"), requiredText(reply, "username"));
        } catch (IOException | Rejected | RuntimeException failure) {
            closeSocket(connection);
            throw failure;
        }
    }

    String createRoom() throws IOException, Rejected {
        var reply = exchange(CREATE_ROOM, CREATE_ROOM_RESULT, null, Map.of());
        String room = requiredText(reply, "roomCode");
        if (!room.equals(reply.roomCode())) throw invalidReply();
        return room;
    }

    void closeRoom(String room) throws IOException, Rejected {
        exchange(CLOSE_ROOM, CLOSE_ROOM_RESULT, room, Map.of());
    }

    void ping() throws IOException, Rejected {
        exchange(PING, PONG, null, Map.of());
    }

    String startPoll(String room, String question, Map<String, String> options) throws IOException, Rejected {
        var reply = exchange(START_POLL, START_POLL_RESULT, room, Map.of("question", question, "options", options));
        return requiredText(reply, "pollId");
    }

    Map<?, ?> closePoll(String room, String poll) throws IOException, Rejected {
        var reply = exchange(CLOSE_POLL, CLOSE_POLL_RESULT, room, Map.of("pollId", poll));
        if (poll.equals(reply.payload().get("pollId")) && reply.payload().get("counts") instanceof Map<?, ?> counts) {
            return counts;
        }
        throw invalidReply();
    }

    void sendQuestion(String room, QuizDraft.QuestionDraft question, boolean buzzer) throws IOException, Rejected {
        exchange(SEND_QUESTION, SEND_QUESTION_RESULT, room, Map.of("question", question.payload(), "buzzer", buzzer));
    }

    void endQuestion(String room) throws IOException, Rejected {
        exchange(END_QUESTION, END_QUESTION_RESULT, room, Map.of());
    }

    String kickPlayer(String room, String playerId) throws IOException, Rejected {
        var reply = exchange(KICK_PLAYER, KICK_PLAYER_RESULT, room, Map.of("playerId", playerId));
        return reply.payload().get("playerName") instanceof String name && !name.isBlank() ? name : playerId;
    }

    String approveRejoin(String room, String joinRequestId) throws IOException, Rejected {
        var reply = exchange(APPROVE_REJOIN, APPROVE_REJOIN_RESULT, room, Map.of("joinRequestId", joinRequestId));
        return reply.payload().get("playerName") instanceof String name && !name.isBlank() ? name : "Player";
    }

    String denyRejoin(String room, String joinRequestId) throws IOException, Rejected {
        var reply = exchange(DENY_REJOIN, DENY_REJOIN_RESULT, room, Map.of("joinRequestId", joinRequestId));
        return reply.payload().get("playerName") instanceof String name && !name.isBlank() ? name : "Player";
    }

    void sendAnnouncement(String room, String message) throws IOException, Rejected {
        exchange(SEND_ANNOUNCEMENT, SEND_ANNOUNCEMENT_RESULT, room, Map.of("message", message));
    }

    void deleteQuestion(String questionId) throws IOException, Rejected {
        exchange(DELETE_BANK_QUESTION, DELETE_BANK_QUESTION_RESULT, null, Map.of("questionId", questionId));
    }

    record ActiveRoom(String roomCode, RoomActivity activity) { }

    ActiveRoom findActiveRoom() throws IOException, Rejected {
        var reply = exchange(GET_ROOM_ACTIVITY, GET_ROOM_ACTIVITY_RESULT, null, Map.of());
        if (!Boolean.TRUE.equals(reply.payload().get("active"))) return null;
        String code = reply.roomCode();
        if (code == null || code.isBlank()) {
            code = requiredText(reply, "roomCode");
        }
        return new ActiveRoom(code, parseActivity(reply));
    }

    RoomActivity activity(String room) throws IOException, Rejected {
        return parseActivity(exchange(GET_ROOM_ACTIVITY, GET_ROOM_ACTIVITY_RESULT, room, Map.of()));
    }

    private RoomActivity parseActivity(ProtocolMessage reply) throws IOException {
        Map<String, Object> payload = reply.payload();
        if (!(payload.get("hasQuestions") instanceof Boolean hasQuestions)
                || !(payload.get("pollId") instanceof String pollId)
                || !(payload.get("counts") instanceof Map<?, ?> counts)) throw invalidReply();
        try {
            String pollQuestion = payload.get("pollQuestion") instanceof String q ? q : "";
            var pollOptions = new java.util.LinkedHashMap<String, String>();
            if (payload.get("pollOptions") instanceof Map<?, ?> rawOptions) {
                rawOptions.forEach((k, v) -> {
                    if (k instanceof String key && v instanceof String val) pollOptions.put(key, val);
                });
            }
            long remainingMs = payload.get("remainingMs") instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
            int answeredCount = payload.get("answeredCount") instanceof Number n ? Math.max(0, n.intValue()) : 0;
            int participantCount = payload.get("participantCount") instanceof Number n ? Math.max(0, n.intValue()) : 0;
            String buzzerWinnerName = payload.get("buzzerWinnerName") instanceof String name ? name : "";
            var players = new ArrayList<PlayerInfo>();
            if (payload.get("players") instanceof List<?> rawPlayers) {
                for (Object item : rawPlayers) {
                    if (item instanceof Map<?, ?> row
                            && row.get("playerId") instanceof String id
                            && row.get("playerName") instanceof String name) {
                        players.add(new PlayerInfo(id, name));
                    }
                }
            }
            var pendingJoins = new ArrayList<PendingJoinInfo>();
            if (payload.get("pendingJoins") instanceof List<?> rawPending) {
                for (Object item : rawPending) {
                    if (item instanceof Map<?, ?> row
                            && row.get("requestId") instanceof String reqId
                            && row.get("playerName") instanceof String name) {
                        pendingJoins.add(new PendingJoinInfo(reqId, name));
                    }
                }
            }
            var leaderboard = new ArrayList<Standing>();
            if (payload.get("leaderboard") instanceof List<?> rawBoard) {
                for (Object item : rawBoard) {
                    if (item instanceof Map<?, ?> row
                            && row.get("rank") instanceof Number rank
                            && row.get("playerName") instanceof String name
                            && row.get("score") instanceof Number score) {
                        leaderboard.add(new Standing(rank.intValue(), name, score.intValue()));
                    }
                }
            }
            return new RoomActivity(QuizState.valueOf(requiredText(reply, "quizState")),
                    hasQuestions, pollId.isEmpty() ? null : pollId, counts,
                    pollQuestion, pollOptions, remainingMs, answeredCount, participantCount,
                    buzzerWinnerName, List.copyOf(players), List.copyOf(pendingJoins), List.copyOf(leaderboard));
        } catch (IllegalArgumentException failure) {
            throw invalidReply();
        }
    }

    List<QuestionChoice> listQuestions() throws IOException, Rejected {
        var questions = new ArrayList<QuestionChoice>();
        for (var item : catalog(LIST_BANK_QUESTIONS, LIST_BANK_QUESTIONS_RESULT)) {
            questions.add(new QuestionChoice(requiredText(item, "questionId"), requiredText(item, "preview")));
        }
        return questions;
    }

    QuizDraft.QuestionDraft getQuestion(String questionId) throws IOException, Rejected {
        var reply = exchange(GET_BANK_QUESTION, GET_BANK_QUESTION_RESULT, null, Map.of("questionId", questionId));
        if (!questionId.equals(reply.payload().get("questionId"))) throw invalidReply();
        try {
            return QuizDraft.QuestionDraft.fromPayload(reply.payload().get("question"));
        } catch (IllegalArgumentException failure) {
            throw invalidReply();
        }
    }

    String saveQuestion(String questionId, QuizDraft.QuestionDraft question)
            throws IOException, Rejected {
        Map<String, Object> payload = questionId == null ? Map.of("question", question.payload())
                : Map.of("questionId", questionId, "question", question.payload());
        var reply = exchange(SAVE_BANK_QUESTION, SAVE_BANK_QUESTION_RESULT, null, payload);
        String saved = requiredText(reply, "questionId");
        if (questionId != null && !questionId.equals(saved)) throw invalidReply();
        return saved;
    }

    private List<Map<?, ?>> catalog(String type, String result)
            throws IOException, Rejected {
        var rows = new ArrayList<Map<?, ?>>();
        String after = "0";
        while (true) {
            var payload = exchange(type, result, null, Map.of("after", after)).payload();
            if (!(payload.get("items") instanceof List<?> items) || !(payload.get("nextAfter") instanceof String next)) {
                throw invalidReply();
            }
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> row)) throw invalidReply();
                rows.add(row);
            }
            if (next.isEmpty()) return rows;
            boolean advances = next.length() > after.length()
                    || (next.length() == after.length() && next.compareTo(after) > 0);
            if (items.isEmpty() || !next.matches("[1-9][0-9]{0,19}") || !advances) throw invalidReply();
            after = next;
        }
    }

    void finishQuiz(String room) throws IOException, Rejected {
        var reply = exchange(FINISH_QUIZ, FINISH_QUIZ_RESULT, room, Map.of());
        if (!Boolean.TRUE.equals(reply.payload().get("persisted"))) throw invalidReply();
    }

    private ProtocolMessage exchange(String type, String expected, String room, Map<String, Object> payload)
            throws IOException, Rejected {
        SSLSocket connection;
        synchronized (this) {
            if (closed || socket == null) throw new EOFException("The host connection is closed.");
            connection = socket;
        }
        String id = Long.toString(++nextRequestId);
        var request = new ProtocolMessage(type, id, room, null, null, payload);
        var output = connection.getOutputStream();
        output.write(MessageCodec.encodeLine(request));
        output.flush();
        byte[] frame = frames.nextFrame();
        if (frame == null) throw new EOFException("The server closed the host connection.");
        var reply = MessageCodec.decodeJson(frame);
        if (!expected.equals(reply.type()) || !id.equals(reply.requestId())
                || (room != null && !room.equals(reply.roomCode()))) throw invalidReply();
        if ("ERROR".equals(reply.status()) && reply.errorCode() != null) {
            Object message = reply.payload().get("message");
            throw new Rejected(reply.errorCode(), message instanceof String text ? text : "Server rejected " + type);
        }
        if (!"OK".equals(reply.status()) || reply.errorCode() != null) throw invalidReply();
        return reply;
    }

    private static SSLContext trust(Path certificate) throws GeneralSecurityException, IOException {
        var trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        try (var file = Files.newInputStream(certificate)) {
            trusted.setCertificateEntry("server", CertificateFactory.getInstance("X.509").generateCertificate(file));
        }
        var manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        manager.init(trusted);
        var context = SSLContext.getInstance("TLSv1.3");
        context.init(null, manager.getTrustManagers(), null);
        return context;
    }

    private static String requiredText(ProtocolMessage reply, String key) throws IOException {
        return requiredText(reply.payload(), key);
    }

    private static String requiredText(Map<?, ?> payload, String key) throws IOException {
        if (payload.get(key) instanceof String value && !value.isBlank()) return value;
        throw invalidReply();
    }

    private static IOException invalidReply() {
        return new IOException("The secure host server returned an unexpected reply.");
    }

    @Override
    public void close() {
        SSLSocket connection;
        synchronized (this) {
            closed = true;
            connection = socket;
            socket = null;
        }
        if (connection != null) closeSocket(connection);
    }

    private static void closeSocket(SSLSocket connection) {
        try {
            connection.close();
        } catch (IOException ignored) {
            // A closed connection cannot be reused.
        }
    }
}
