package com.quizarena.security;

import com.quizarena.db.QuizDao;
import com.quizarena.db.ResultDao;
import com.quizarena.poll.PollException;
import com.quizarena.poll.PollRequestHandler;
import com.quizarena.poll.PollService;
import com.quizarena.poll.PollSnapshot;
import com.quizarena.protocol.MessageHandler;
import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.protocol.RequestContext;
import com.quizarena.quiz.QuizException;
import com.quizarena.quiz.QuizDraft;
import com.quizarena.quiz.QuizRequestHandler;
import com.quizarena.quiz.QuizService;
import com.quizarena.quiz.QuizState;
import com.quizarena.security.tls.AuthenticatedTlsCommandHandler;
import com.quizarena.security.tls.TlsSessionContext;
import com.quizarena.server.RoomException;
import com.quizarena.server.RoomRegistry;
import com.quizarena.udp.multicast.AnnouncingEventSink;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.LongFunction;

import static com.quizarena.protocol.MessageTypes.*;

/** Owns trusted host-to-room authorization and cross-feature lifecycle rules. */
public final class HostCommandCoordinator implements AuthenticatedTlsCommandHandler, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(HostCommandCoordinator.class.getName());

    private static final class HostRoom implements AutoCloseable {
        final long hostId;
        volatile long sessionId;
        final String roomCode;
        final PollService polls;
        volatile QuizService quiz;
        final AnnouncingEventSink events;
        boolean quizStartPending;
        boolean quizFinishPending;

        HostRoom(long hostId, long sessionId, String roomCode, PollService polls, QuizService quiz,
                 AnnouncingEventSink events) {
            this.hostId = hostId;
            this.sessionId = sessionId;
            this.roomCode = roomCode;
            this.polls = polls;
            this.quiz = quiz;
            this.events = events;
        }

        @Override public void close() {
            polls.close();
            quiz.close();
        }
    }

    private final Object lock = new Object();
    private final RoomRegistry rooms;
    private final QuizSessionStore sessions;
    private final LongFunction<QuizDao> quizzesForHost;
    private final ResultDao results;
    private final BiConsumer<String, String> announce;
    private final Map<String, HostRoom> activeRooms = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public HostCommandCoordinator(RoomRegistry rooms, QuizSessionStore sessions,
                                  LongFunction<QuizDao> quizzesForHost, ResultDao results,
                                  BiConsumer<String, String> announce) {
        this.rooms = Objects.requireNonNull(rooms, "rooms");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.quizzesForHost = Objects.requireNonNull(quizzesForHost, "quizzesForHost");
        this.results = Objects.requireNonNull(results, "results");
        this.announce = Objects.requireNonNull(announce, "announce");
    }

    /**
     * Routes player requests to the same room-scoped services controlled by the TLS host channel.
     * Register this single handler on the gameplay dispatcher after constructing the coordinator.
     */
    public MessageHandler gameplayHandler() {
        return new MessageHandler() {
            @Override public void handle(ProtocolMessage request, RequestContext context) {
                ensureOpen();
                String code = context.roomCode();
                HostRoom room = code == null ? null : activeRooms.get(code);
                if (room == null) {
                    context.reply(new ProtocolMessage(gameplayResponseType(request.type()), request.requestId(),
                            request.roomCode(), "ERROR", "ROOM_NOT_FOUND", Map.of()));
                    return;
                }
                if (SUBMIT_VOTE.equals(request.type())) {
                    new PollRequestHandler(room.polls).handle(request, context);
                } else {
                    new QuizRequestHandler(room.quiz).handle(request, context);
                }
            }
        };
    }

    public Set<String> gameplayTypes() {
        return Set.of(SUBMIT_VOTE, SUBMIT_ANSWER, PRESS_BUZZER, GET_LEADERBOARD);
    }

    void playerJoined(RoomRegistry.Joined joined) {
        HostRoom room = activeRooms.get(joined.roomCode());
        if (room != null) {
            room.polls.sendOpenPoll(event -> rooms.sendToPlayer(joined.roomCode(), joined.player().id(), event));
        }
    }

    void playerLeft(RoomRegistry.Left left) {
        HostRoom room = activeRooms.get(left.roomCode());
        if (room != null) {
            room.quiz.onPlayerLeft(left.player().id());
        }
    }

    @Override
    public void handle(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        try {
            switch (request.type()) {
                case CREATE_ROOM -> createRoom(request, session, host);
                case CLOSE_ROOM -> closeRoom(request, session, host);
                case START_POLL -> startPoll(request, session, host);
                case CLOSE_POLL -> closePoll(request, session, host);
                case SEND_QUESTION -> sendQuestion(request, session, host);
                case END_QUESTION -> endQuestion(request, session, host);
                case KICK_PLAYER -> kickPlayer(request, session, host);
                case APPROVE_REJOIN -> approveRejoin(request, session, host);
                case DENY_REJOIN -> denyRejoin(request, session, host);
                case SEND_ANNOUNCEMENT -> sendAnnouncement(request, session, host);
                case GET_ROOM_ACTIVITY -> roomActivity(request, session, host);
                case START_QUIZ -> startQuiz(request, session, host);
                case NEXT_QUESTION -> nextQuestion(request, session, host);
                case OPEN_BUZZER -> openBuzzer(request, session, host);
                case FINISH_QUIZ -> finishQuiz(request, session, host);
                default -> replyError(session, request, "BAD_REQUEST", "Unsupported host command");
            }
        } catch (RoomException | PollException | QuizException failure) {
            String code = failure instanceof RoomException room ? room.code()
                    : failure instanceof PollException poll ? poll.code()
                    : ((QuizException) failure).code();
            replyError(session, request, code, failure.getMessage());
        } catch (SQLException failure) {
            LOG.log(System.Logger.Level.ERROR, "Database operation failed for " + request.type(), failure);
            replyError(session, request, "INTERNAL_ERROR", "The server could not complete the database operation");
        } catch (IllegalArgumentException failure) {
            replyError(session, request, "BAD_REQUEST", failure.getMessage());
        } catch (RuntimeException failure) {
            LOG.log(System.Logger.Level.ERROR, "Host command failed: " + request.type(), failure);
            replyError(session, request, "INTERNAL_ERROR", "The server could not complete the request");
        }
    }

    private void createRoom(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host)
            throws SQLException {
        String roomCode;
        long sessionId = -1;
        synchronized (lock) {
            ensureOpen();
            if (activeRooms.values().stream().anyMatch(room -> room.hostId == host.id())) {
                throw new IllegalArgumentException("This host already owns an open room");
            }
            roomCode = rooms.createRoom();
            PollService polls = null;
            QuizService quiz = null;
            try {
                sessionId = sessions.create(host.id(), roomCode);
                var events = new AnnouncingEventSink(rooms.eventSink(roomCode), announce);
                polls = new PollService(roomCode, rooms, events);
                quiz = new QuizService(roomCode, sessionId, rooms.maxPlayersPerRoom(), rooms, events,
                        quizzesForHost.apply(host.id()), results);
                activeRooms.put(roomCode, new HostRoom(host.id(), sessionId, roomCode, polls, quiz, events));
            } catch (SQLException | RuntimeException failure) {
                if (quiz != null) quiz.close();
                if (polls != null) polls.close();
                if (sessionId > 0) {
                    try {
                        sessions.close(host.id(), sessionId);
                    } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                rooms.closeRoom(roomCode);
                throw failure;
            }
        }
        replyOk(session, request, roomCode,
                Map.of("roomCode", roomCode, "sessionId", Long.toString(sessionId)));
    }

    private void closeRoom(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host)
            throws SQLException {
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current quiz command to finish.");
            }
            // Keep the room usable if persistence fails, so the host can retry cleanup.
            sessions.close(room.hostId, room.sessionId);
            releaseRoom(room);
            activeRooms.remove(room.roomCode);
        }
        replyOk(session, request, room.roomCode, Map.of());
    }

    private void startPoll(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String question = text(request.payload(), "question");
        Map<String, String> options = stringMap(request.payload().get("options"), "options");
        String roomCode;
        String pollId;
        synchronized (lock) {
            HostRoom room = ownedRoom(request, host);
            QuizState state = room.quiz.state();
            boolean betweenLiveQuestions = state == QuizState.QUESTION_REVIEW && room.quiz.hasLiveQuestions();
            if (room.quizStartPending || room.quizFinishPending
                    || (state != QuizState.LOBBY && state != QuizState.FINISHED && !betweenLiveQuestions)) {
                throw new IllegalArgumentException("Wait for the current question to end before starting a poll.");
            }
            var poll = room.polls.startPoll(question, options);
            roomCode = room.roomCode;
            pollId = poll.pollId();
        }
        replyOk(session, request, roomCode, Map.of("pollId", pollId));
    }

    private void closePoll(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String roomCode;
        String pollId;
        Map<String, Integer> counts;
        synchronized (lock) {
            HostRoom room = ownedRoom(request, host);
            var poll = room.polls.closePoll(text(request.payload(), "pollId"));
            roomCode = room.roomCode;
            pollId = poll.pollId();
            counts = poll.counts();
        }
        replyOk(session, request, roomCode, Map.of("pollId", pollId, "counts", counts));
    }

    private void startQuiz(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host)
            throws SQLException {
        String quizId = text(request.payload(), "quizId");
        String buzzerQuestionId = optionalText(request.payload().get("buzzerQuestionId"));
        HostRoom room;
        QuizService targetQuiz;
        long targetSessionId;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Quiz start is already in progress");
            }
            if (room.polls.currentPoll()
                    .filter(poll -> poll.state() == com.quizarena.poll.PollSnapshot.State.OPEN).isPresent()) {
                throw new QuizException("BAD_REQUEST", "Close the active poll before starting the quiz");
            }
            startFreshQuizSessionIfFinished(room, host);
            targetQuiz = room.quiz;
            targetSessionId = room.sessionId;
            room.quizStartPending = true;
        }
        targetQuiz.startQuiz(quizId, buzzerQuestionId).whenComplete((ignored, failure) -> {
            if (failure == null) markSessionRunning(room.hostId, targetSessionId, quizId);
            synchronized (lock) { room.quizStartPending = false; }
            complete(session, request, room.roomCode, failure, Map.of("quizId", quizId));
        });
    }

    private void sendQuestion(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host)
            throws SQLException {
        var question = QuizDraft.QuestionDraft.fromPayload(request.payload().get("question"));
        if (!(request.payload().get("buzzer") instanceof Boolean buzzer)) {
            throw new IllegalArgumentException("Choose whether to use the buzzer for this question.");
        }
        HostRoom room;
        QuizService targetQuiz;
        long targetSessionId;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current room action to finish.");
            }
            if (room.polls.currentPoll().filter(poll -> poll.state() == PollSnapshot.State.OPEN).isPresent()) {
                throw new QuizException("BAD_REQUEST", "Close the active poll before sending a question.");
            }
            startFreshQuizSessionIfFinished(room, host);
            targetQuiz = room.quiz;
            targetSessionId = room.sessionId;
            room.quizStartPending = true;
        }
        targetQuiz.sendQuestion(question, buzzer).whenComplete((ignored, failure) -> {
            if (failure == null) markSessionRunning(room.hostId, targetSessionId, null);
            synchronized (lock) { room.quizStartPending = false; }
            complete(session, request, room.roomCode, failure, Map.of());
        });
    }

    private void startFreshQuizSessionIfFinished(HostRoom room, AuthenticatedHost host) throws SQLException {
        if (room.quiz.state() != QuizState.FINISHED) return;
        if (rooms.players(room.roomCode).isEmpty()) {
            throw new QuizException("BAD_REQUEST", "Wait for a student to join the room.");
        }
        long nextSessionId = sessions.create(host.id(), room.roomCode);
        QuizService nextQuiz;
        try {
            nextQuiz = new QuizService(room.roomCode, nextSessionId, rooms.maxPlayersPerRoom(), rooms,
                    room.events, quizzesForHost.apply(host.id()), results);
        } catch (RuntimeException failure) {
            try {
                sessions.close(host.id(), nextSessionId);
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        QuizService previous = room.quiz;
        nextQuiz.seedScores(previous.currentScores());
        room.sessionId = nextSessionId;
        room.quiz = nextQuiz;
        previous.close();
    }

    private void endQuestion(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current room action to finish.");
            }
        }
        room.quiz.endCurrentRound().whenComplete((ignored, failure) ->
                complete(session, request, room.roomCode, failure, Map.of()));
    }

    private void kickPlayer(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String playerId = text(request.payload(), "playerId");
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
        }
        var removed = rooms.kick(room.roomCode, playerId)
                .orElseThrow(() -> new RoomException("INVALID_PLAYER", "That player is no longer in the room."));
        replyOk(session, request, room.roomCode,
                Map.of("playerId", removed.id(), "playerName", removed.name()));
    }

    private void approveRejoin(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String joinRequestId = text(request.payload(), "joinRequestId");
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
        }
        var joined = rooms.approveRejoin(room.roomCode, joinRequestId)
                .orElseThrow(() -> new RoomException("INVALID_PLAYER", "That rejoin request is no longer pending."));
        replyOk(session, request, room.roomCode,
                Map.of("playerId", joined.player().id(), "playerName", joined.player().name()));
    }

    private void denyRejoin(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String joinRequestId = text(request.payload(), "joinRequestId");
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
        }
        var denied = rooms.denyRejoin(room.roomCode, joinRequestId)
                .orElseThrow(() -> new RoomException("INVALID_PLAYER", "That rejoin request is no longer pending."));
        replyOk(session, request, room.roomCode, Map.of("playerName", denied.playerName()));
    }

    private void sendAnnouncement(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String message = text(request.payload(), "message");
        if (message.length() > com.quizarena.udp.multicast.MulticastAnnouncer.MAX_MESSAGE_CHARS) {
            throw new IllegalArgumentException("Announcement must be at most "
                    + com.quizarena.udp.multicast.MulticastAnnouncer.MAX_MESSAGE_CHARS + " characters.");
        }
        String roomCode;
        synchronized (lock) {
            HostRoom room = ownedRoom(request, host);
            roomCode = room.roomCode;
        }
        announce.accept(roomCode, message);
        replyOk(session, request, roomCode, Map.of("message", message));
    }

    private void roomActivity(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        String normalizedRoom;
        Map<String, Object> activity = new HashMap<>();
        synchronized (lock) {
            HostRoom room;
            if (request.roomCode() == null || request.roomCode().isBlank()) {
                ensureOpen();
                room = activeRooms.values().stream()
                        .filter(candidate -> candidate.hostId == host.id())
                        .findFirst()
                        .orElse(null);
                if (room == null) {
                    replyOk(session, request, null, Map.of("active", false));
                    return;
                }
            } else {
                room = ownedRoom(request, host);
            }
            normalizedRoom = room.roomCode;
            var openPoll = room.polls.currentPoll().filter(poll -> poll.state() == PollSnapshot.State.OPEN);
            var quizSnapshot = room.quiz.activitySnapshot();
            var roster = rooms.players(room.roomCode).stream()
                    .map(p -> Map.of("playerId", p.id(), "playerName", p.name()))
                    .toList();
            var pending = rooms.pendingJoins(room.roomCode).stream()
                    .map(req -> Map.of("requestId", req.requestId(), "playerName", req.playerName()))
                    .toList();
            activity.put("active", true);
            activity.put("roomCode", normalizedRoom);
            activity.put("quizState", quizSnapshot.state().name());
            activity.put("hasQuestions", quizSnapshot.hasLiveQuestions());
            activity.put("pollId", openPoll.map(PollSnapshot::pollId).orElse(""));
            activity.put("counts", openPoll.map(PollSnapshot::counts).orElse(Map.of()));
            activity.put("pollQuestion", openPoll.map(PollSnapshot::question).orElse(""));
            activity.put("pollOptions", openPoll.map(PollSnapshot::options).orElse(Map.of()));
            activity.put("remainingMs", quizSnapshot.remainingMs());
            activity.put("answeredCount", quizSnapshot.answeredCount());
            activity.put("participantCount", quizSnapshot.participantCount());
            activity.put("buzzerWinnerName", quizSnapshot.buzzerWinnerName());
            activity.put("players", roster);
            activity.put("playerCount", roster.size());
            activity.put("pendingJoins", pending);
            activity.put("leaderboard", quizSnapshot.leaderboard());
        }
        replyOk(session, request, normalizedRoom, activity);
    }

    private void nextQuestion(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current room action to finish.");
            }
        }
        room.quiz.nextQuestion().whenComplete((ignored, failure) ->
                complete(session, request, room.roomCode, failure, Map.of()));
    }

    private void openBuzzer(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current room action to finish.");
            }
        }
        Duration buzz = Duration.ofSeconds(wholeNumber(request.payload(), "buzzDurationSeconds", 1, 600));
        Duration answer = Duration.ofSeconds(wholeNumber(request.payload(), "answerDurationSeconds", 1, 600));
        room.quiz.openBuzzer(buzz, answer).whenComplete((ignored, failure) ->
                complete(session, request, room.roomCode, failure, Map.of()));
    }

    private void finishQuiz(ProtocolMessage request, TlsSessionContext session, AuthenticatedHost host) {
        HostRoom room;
        synchronized (lock) {
            room = ownedRoom(request, host);
            if (room.quizStartPending || room.quizFinishPending) {
                throw new QuizException("BAD_REQUEST", "Wait for the current room action to finish.");
            }
            room.quizFinishPending = true;
        }
        room.quiz.finishQuiz().whenComplete((snapshot, failure) -> {
            synchronized (lock) { room.quizFinishPending = false; }
            complete(session, request, room.roomCode, failure, Map.of("persisted", true));
        });
    }

    private void markSessionRunning(long hostId, long sessionId, String quizId) {
        try {
            sessions.markRunning(hostId, sessionId, quizId);
        } catch (SQLException | RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Could not mark quiz session RUNNING in database", failure);
        }
    }

    private HostRoom ownedRoom(ProtocolMessage request, AuthenticatedHost host) {
        synchronized (lock) {
            ensureOpen();
            if (request.roomCode() == null || request.roomCode().isBlank()) {
                throw new IllegalArgumentException("roomCode is required");
            }
            HostRoom room = activeRooms.get(request.roomCode().strip().toUpperCase(Locale.ROOT));
            if (room == null) throw new RoomException("ROOM_NOT_FOUND", "Room does not exist");
            if (room.hostId != host.id()) throw new RoomException("UNAUTHORIZED", "Host does not own this room");
            return room;
        }
    }

    private void complete(TlsSessionContext session, ProtocolMessage request, String roomCode,
                          Throwable failure, Map<String, Object> payload) {
        if (failure == null) {
            replyOk(session, request, roomCode, payload);
            return;
        }
        Throwable cause = unwrap(failure);
        if (cause instanceof PollException poll) replyError(session, request, poll.code(), poll.getMessage());
        else if (cause instanceof QuizException quiz) replyError(session, request, quiz.code(), quiz.getMessage());
        else if (cause instanceof IllegalArgumentException) replyError(session, request, "BAD_REQUEST", cause.getMessage());
        else {
            LOG.log(System.Logger.Level.ERROR, "Asynchronous host command failed: " + request.type(), cause);
            replyError(session, request, "INTERNAL_ERROR", "The server could not complete the request");
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) current = current.getCause();
        return current;
    }

    private static void replyOk(TlsSessionContext session, ProtocolMessage request,
                                String roomCode, Map<String, Object> payload) {
        send(session, new ProtocolMessage(responseType(request.type()), request.requestId(), roomCode,
                "OK", null, payload));
    }

    private static void replyError(TlsSessionContext session, ProtocolMessage request, String code, String message) {
        send(session, new ProtocolMessage(responseType(request.type()), request.requestId(), request.roomCode(),
                "ERROR", code, Map.of("message", message == null ? "Request rejected" : message)));
    }

    private static void send(TlsSessionContext session, ProtocolMessage response) {
        try { session.send(response); }
        catch (IOException failure) { LOG.log(System.Logger.Level.DEBUG, "TLS reply could not be delivered", failure); }
    }

    private static String responseType(String type) {
        return switch (type) {
            case CREATE_ROOM -> CREATE_ROOM_RESULT;
            case CLOSE_ROOM -> CLOSE_ROOM_RESULT;
            case START_POLL -> START_POLL_RESULT;
            case CLOSE_POLL -> CLOSE_POLL_RESULT;
            case START_QUIZ -> START_QUIZ_RESULT;
            case NEXT_QUESTION -> NEXT_QUESTION_RESULT;
            case OPEN_BUZZER -> OPEN_BUZZER_RESULT;
            case FINISH_QUIZ -> FINISH_QUIZ_RESULT;
            case SEND_QUESTION -> SEND_QUESTION_RESULT;
            case END_QUESTION -> END_QUESTION_RESULT;
            case KICK_PLAYER -> KICK_PLAYER_RESULT;
            case APPROVE_REJOIN -> APPROVE_REJOIN_RESULT;
            case DENY_REJOIN -> DENY_REJOIN_RESULT;
            case SEND_ANNOUNCEMENT -> SEND_ANNOUNCEMENT_RESULT;
            case GET_ROOM_ACTIVITY -> GET_ROOM_ACTIVITY_RESULT;
            default -> type;
        };
    }

    private static String gameplayResponseType(String type) {
        return GET_LEADERBOARD.equals(type) ? LEADERBOARD_RESULT : type + "_RESULT";
    }

    private static String text(Map<String, Object> payload, String name) {
        Object value = payload.get(name);
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(name + " is required");
        return text.strip();
    }

    private static String optionalText(Object value) {
        if (value == null) return null;
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("Invalid optional text");
        return text.strip();
    }

    private static Map<String, String> stringMap(Object value, String name) {
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException(name + " is required");
        Map<String, String> result = new LinkedHashMap<>();
        source.forEach((key, label) -> {
            if (!(key instanceof String id) || !(label instanceof String text)) {
                throw new IllegalArgumentException(name + " must contain text keys and values");
            }
            result.put(id, text);
        });
        return result;
    }

    private static long wholeNumber(Map<String, Object> payload, String name, long minimum, long maximum) {
        Object value = payload.get(name);
        if (!(value instanceof Number number)) throw new IllegalArgumentException(name + " is required");
        long result = number.longValue();
        if (number.doubleValue() != result || result < minimum || result > maximum) {
            throw new IllegalArgumentException(name + " must be between " + minimum + " and " + maximum);
        }
        return result;
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("Host coordinator is closed");
    }

    private void releaseRoom(HostRoom room) {
        room.close();
        if (rooms.closeRoom(room.roomCode)) room.events.announce(room.roomCode, ROOM_CLOSED);
    }

    @Override public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            for (var room : activeRooms.values()) {
                try {
                    sessions.close(room.hostId, room.sessionId);
                } catch (SQLException failure) {
                    LOG.log(System.Logger.Level.WARNING, "Could not mark the room session closed during shutdown", failure);
                } finally {
                    releaseRoom(room);
                }
            }
            activeRooms.clear();
        }
    }
}
