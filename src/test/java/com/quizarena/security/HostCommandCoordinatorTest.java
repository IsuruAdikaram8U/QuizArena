package com.quizarena.security;

import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.protocol.RequestContext;
import com.quizarena.security.tls.TlsSessionContext;
import com.quizarena.server.RoomRegistry;
import com.quizarena.server.TestSessions;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.quizarena.protocol.MessageTypes.*;
import static org.junit.jupiter.api.Assertions.*;

class HostCommandCoordinatorTest {
    @Test
    void createsOwnedRoomAndCoordinatesPollLifecycle() {
        var rooms = new RoomRegistry(32, 1);
        var sessionIds = new AtomicLong(100);
        try (var coordinator = coordinator(rooms, (hostId, roomCode) -> sessionIds.incrementAndGet())) {
            var owner = new AuthenticatedHost(7, "owner");
            var connection = new FakeSession(owner);

            coordinator.handle(request(CREATE_ROOM, "r1", null, Map.of()), connection, owner);
            ProtocolMessage created = connection.last();
            assertSuccess(created, CREATE_ROOM_RESULT, "r1");
            String roomCode = (String) created.payload().get("roomCode");
            assertEquals("101", created.payload().get("sessionId"));
            assertTrue(rooms.isOpen(roomCode));

            coordinator.handle(request(START_POLL, "r2", roomCode,
                    Map.of("question", "Choose one", "options", Map.of("A", "Alpha", "B", "Beta"))),
                    connection, owner);
            assertSuccess(connection.last(), START_POLL_RESULT, "r2");
            String pollId = (String) connection.last().payload().get("pollId");

            coordinator.handle(request(START_QUIZ, "r3", roomCode, Map.of("quizId", "1")), connection, owner);
            assertError(connection.last(), START_QUIZ_RESULT, "r3", "BAD_REQUEST");

            coordinator.handle(request(CLOSE_POLL, "r4", roomCode, Map.of("pollId", pollId)), connection, owner);
            assertSuccess(connection.last(), CLOSE_POLL_RESULT, "r4");
            assertEquals(pollId, connection.last().payload().get("pollId"));

            coordinator.handle(request(GET_ROOM_ACTIVITY, "r5", roomCode.toLowerCase(), Map.of()), connection, owner);
            assertSuccess(connection.last(), GET_ROOM_ACTIVITY_RESULT, "r5");
            assertEquals(roomCode, connection.last().roomCode());
            assertEquals(0, connection.last().payload().get("playerCount"));
            assertTrue(connection.last().payload().get("players") instanceof List<?>);
            assertTrue(connection.last().payload().get("leaderboard") instanceof List<?>);
        }
        assertFalse(rooms.players("unused").iterator().hasNext());
    }

    @Test
    void rejectsAnotherHostAndRollsBackRoomWhenSessionInsertFails() {
        var rooms = new RoomRegistry(32, 1);
        var capturedRoom = new AtomicReference<String>();
        CreateSession failing = (hostId, roomCode) -> {
            capturedRoom.set(roomCode);
            throw new SQLException("offline details");
        };
        try (var coordinator = coordinator(rooms, failing)) {
            var owner = new AuthenticatedHost(7, "owner");
            var connection = new FakeSession(owner);
            coordinator.handle(request(CREATE_ROOM, "r1", null, Map.of()), connection, owner);
            assertError(connection.last(), CREATE_ROOM_RESULT, "r1", "INTERNAL_ERROR");
            assertFalse(connection.last().payload().toString().contains("offline details"));
            assertFalse(rooms.isOpen(capturedRoom.get()));
        }

        var secondRooms = new RoomRegistry(32, 1);
        try (var coordinator = coordinator(secondRooms, (hostId, roomCode) -> 1)) {
            var owner = new AuthenticatedHost(7, "owner");
            var ownerConnection = new FakeSession(owner);
            coordinator.handle(request(CREATE_ROOM, "r2", null, Map.of()), ownerConnection, owner);
            String roomCode = (String) ownerConnection.last().payload().get("roomCode");

            var intruder = new AuthenticatedHost(8, "intruder");
            var intruderConnection = new FakeSession(intruder);
            coordinator.handle(request(START_POLL, "r3", roomCode,
                    Map.of("question", "No", "options", Map.of("A", "A", "B", "B"))),
                    intruderConnection, intruder);
            assertError(intruderConnection.last(), START_POLL_RESULT, "r3", "UNAUTHORIZED");
        }
    }

    @Test
    void gameplayBridgeRejectsRequestsWithoutAnActiveHostRoom() {
        var rooms = new RoomRegistry(32, 1);
        try (var coordinator = coordinator(rooms, (hostId, roomCode) -> 1)) {
            var context = new FakePlayerContext("MISSING");
            coordinator.gameplayHandler().handle(
                    request(SUBMIT_VOTE, "p1", "MISSING", Map.of("pollId", "p", "optionId", "A")),
                    context);
            assertError(context.last(), SUBMIT_VOTE_RESULT, "p1", "ROOM_NOT_FOUND");
            assertEquals(Set.of(SUBMIT_VOTE, SUBMIT_ANSWER, PRESS_BUZZER, GET_LEADERBOARD),
                    coordinator.gameplayTypes());
        }
    }

    @Test
    void keepsRoomOpenWhenCloseCannotBePersistedAndAllowsRetry() {
        var rooms = new RoomRegistry(32, 1);
        var fail = new AtomicBoolean(true);
        var sessions = new QuizSessionStore() {
            @Override public long create(long hostId, String roomCode) { return 42; }

            @Override public void close(long hostId, long sessionId) throws SQLException {
                assertEquals(7, hostId);
                assertEquals(42, sessionId);
                if (fail.getAndSet(false)) throw new SQLException("database unavailable");
            }
        };
        try (var coordinator = coordinator(rooms, sessions)) {
            var owner = new AuthenticatedHost(7, "owner");
            var connection = new FakeSession(owner);
            coordinator.handle(request(CREATE_ROOM, "create", null, Map.of()), connection, owner);
            assertSuccess(connection.last(), CREATE_ROOM_RESULT, "create");
            String room = connection.last().roomCode();

            coordinator.handle(request(CLOSE_ROOM, "first-close", room, Map.of()), connection, owner);
            assertError(connection.last(), CLOSE_ROOM_RESULT, "first-close", "INTERNAL_ERROR");
            assertTrue(rooms.isOpen(room));

            coordinator.handle(request(CLOSE_ROOM, "retry", room, Map.of()), connection, owner);
            assertSuccess(connection.last(), CLOSE_ROOM_RESULT, "retry");
            assertFalse(rooms.isOpen(room));
        }
    }

    @Test
    void allowsSendingMoreQuizzesAndPollsInSameRoomAfterFinishQuiz() throws Exception {
        var rooms = new RoomRegistry(32, 4);
        var sessionIds = new AtomicLong(200);
        var savedSessions = new CopyOnWriteArrayList<Long>();
        var sessions = new QuizSessionStore() {
            @Override public long create(long hostId, String roomCode) { return sessionIds.incrementAndGet(); }
            @Override public void close(long hostId, long sessionId) { }
        };
        try (var coordinator = new HostCommandCoordinator(rooms, sessions,
                hostId -> quizId -> { throw new SQLException("quiz loading not expected"); },
                snapshot -> savedSessions.add(snapshot.sessionId()),
                (room, message) -> { })) {
            var owner = new AuthenticatedHost(7, "owner");
            var connection = new FakeSession(owner);

            coordinator.handle(request(CREATE_ROOM, "create", null, Map.of()), connection, owner);
            assertSuccess(connection.last(), CREATE_ROOM_RESULT, "create");
            String room = connection.last().roomCode();

            var session = TestSessions.inMemory("127.0.0.1:10001");
            var joined = rooms.join(room, "Isuru", session, ignored -> { });
            var question = Map.of(
                    "text", "1+1=?",
                    "options", Map.of("A", "1", "B", "2", "C", "3", "D", "4"),
                    "correctOption", "B",
                    "points", 100,
                    "durationSeconds", 20);

            // Quiz 1 -> Finish & save
            coordinator.handle(request(SEND_QUESTION, "q1", room, Map.of("question", question, "buzzer", false)),
                    connection, owner);
            assertSuccess(connection.await("q1"), SEND_QUESTION_RESULT, "q1");
            coordinator.handle(request(END_QUESTION, "e1", room, Map.of()), connection, owner);
            assertSuccess(connection.await("e1"), END_QUESTION_RESULT, "e1");
            coordinator.handle(request(FINISH_QUIZ, "f1", room, Map.of()), connection, owner);
            assertSuccess(connection.await("f1"), FINISH_QUIZ_RESULT, "f1");
            assertEquals(List.of(201L), savedSessions);

            // Poll in the same room after Finish
            coordinator.handle(request(START_POLL, "p1", room,
                    Map.of("question", "Continue?", "options", Map.of("A", "Yes", "B", "No"))), connection, owner);
            assertSuccess(connection.await("p1"), START_POLL_RESULT, "p1");
            String pollId = (String) connection.last().payload().get("pollId");
            coordinator.handle(request(CLOSE_POLL, "p2", room, Map.of("pollId", pollId)), connection, owner);
            assertSuccess(connection.await("p2"), CLOSE_POLL_RESULT, "p2");

            // Quiz 2 in the SAME room without closing it — leaderboard must remain intact
            coordinator.handle(request(SEND_QUESTION, "q2", room, Map.of("question", question, "buzzer", false)),
                    connection, owner);
            assertSuccess(connection.await("q2"), SEND_QUESTION_RESULT, "q2");
            coordinator.handle(request(GET_ROOM_ACTIVITY, "act2", room, Map.of()), connection, owner);
            var act2 = connection.await("act2");
            assertSuccess(act2, GET_ROOM_ACTIVITY_RESULT, "act2");
            var boardWhileQ2Open = (List<?>) act2.payload().get("leaderboard");
            assertEquals(1, boardWhileQ2Open.size());
            assertEquals("Isuru", ((Map<?, ?>) boardWhileQ2Open.getFirst()).get("playerName"));

            coordinator.handle(request(END_QUESTION, "e2", room, Map.of()), connection, owner);
            assertSuccess(connection.await("e2"), END_QUESTION_RESULT, "e2");
            coordinator.handle(request(FINISH_QUIZ, "f2", room, Map.of()), connection, owner);
            assertSuccess(connection.await("f2"), FINISH_QUIZ_RESULT, "f2");
            assertEquals(List.of(201L, 202L), savedSessions);
            assertNotNull(joined.player().id());
        }
    }

    @Test
    void sendsHostAnnouncementForOwnedRoomAndRejectsUnauthorizedOrInvalidMessages() {
        var rooms = new RoomRegistry(32, 1);
        var announcements = new CopyOnWriteArrayList<String>();
        var sessions = new QuizSessionStore() {
            @Override public long create(long hostId, String roomCode) { return 301; }
            @Override public void close(long hostId, long sessionId) { }
        };
        try (var coordinator = new HostCommandCoordinator(rooms, sessions,
                hostId -> quizId -> { throw new SQLException("unused"); },
                snapshot -> { },
                (room, message) -> announcements.add(room + "|" + message))) {
            var owner = new AuthenticatedHost(7, "owner");
            var connection = new FakeSession(owner);
            coordinator.handle(request(CREATE_ROOM, "create", null, Map.of()), connection, owner);
            String room = connection.last().roomCode();

            coordinator.handle(request(SEND_ANNOUNCEMENT, "a1", room, Map.of("message", "Round starts in 1 min")),
                    connection, owner);
            assertSuccess(connection.last(), SEND_ANNOUNCEMENT_RESULT, "a1");
            assertEquals(List.of(room + "|Round starts in 1 min"), announcements);

            coordinator.handle(request(SEND_ANNOUNCEMENT, "a2", room, Map.of("message", "   ")),
                    connection, owner);
            assertError(connection.last(), SEND_ANNOUNCEMENT_RESULT, "a2", "BAD_REQUEST");

            var intruder = new AuthenticatedHost(8, "intruder");
            var intruderConn = new FakeSession(intruder);
            coordinator.handle(request(SEND_ANNOUNCEMENT, "a3", room, Map.of("message", "Hijack")),
                    intruderConn, intruder);
            assertError(intruderConn.last(), SEND_ANNOUNCEMENT_RESULT, "a3", "UNAUTHORIZED");
            assertEquals(1, announcements.size());
        }
    }

    @FunctionalInterface
    private interface CreateSession {
        long create(long hostId, String roomCode) throws SQLException;
    }

    private static HostCommandCoordinator coordinator(RoomRegistry rooms, CreateSession createSession) {
        return coordinator(rooms, new QuizSessionStore() {
            @Override public long create(long hostId, String roomCode) throws SQLException {
                return createSession.create(hostId, roomCode);
            }

            @Override public void close(long hostId, long sessionId) { }
        });
    }

    private static HostCommandCoordinator coordinator(RoomRegistry rooms, QuizSessionStore sessions) {
        return new HostCommandCoordinator(rooms, sessions,
                hostId -> quizId -> { throw new SQLException("quiz loading not expected"); },
                snapshot -> { throw new SQLException("result save not expected"); }, (room, message) -> { });
    }

    private static ProtocolMessage request(String type, String requestId, String roomCode,
                                           Map<String, Object> payload) {
        return new ProtocolMessage(type, requestId, roomCode, null, null, payload);
    }

    private static void assertSuccess(ProtocolMessage response, String type, String requestId) {
        assertEquals(type, response.type());
        assertEquals(requestId, response.requestId());
        assertEquals("OK", response.status());
        assertNull(response.errorCode());
    }

    private static void assertError(ProtocolMessage response, String type, String requestId, String code) {
        assertEquals(type, response.type());
        assertEquals(requestId, response.requestId());
        assertEquals("ERROR", response.status());
        assertEquals(code, response.errorCode());
    }

    private static final class FakeSession implements TlsSessionContext {
        private final AuthenticatedHost host;
        private final List<ProtocolMessage> sent = new CopyOnWriteArrayList<>();

        FakeSession(AuthenticatedHost host) { this.host = host; }
        @Override public void send(ProtocolMessage message) {
            synchronized (this) {
                sent.add(message);
                notifyAll();
            }
        }
        @Override public Optional<AuthenticatedHost> authenticatedHost() { return Optional.of(host); }
        @Override public boolean authenticate(AuthenticatedHost value) { return false; }
        @Override public SocketAddress remoteAddress() { return new InetSocketAddress("127.0.0.1", 1); }
        @Override public String protocol() { return "TLSv1.3"; }
        ProtocolMessage last() { return sent.getLast(); }
        synchronized ProtocolMessage await(String requestId) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                for (int i = sent.size() - 1; i >= 0; i--) {
                    if (requestId.equals(sent.get(i).requestId())) return sent.get(i);
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) fail("Timed out waiting for response to " + requestId);
                wait(Math.min(remainingMs, 50));
            }
        }
    }

    private static final class FakePlayerContext implements RequestContext {
        private final String roomCode;
        private final List<ProtocolMessage> sent = new ArrayList<>();
        FakePlayerContext(String roomCode) { this.roomCode = roomCode; }
        @Override public String connectionId() { return "player-connection"; }
        @Override public String playerId() { return "player-1"; }
        @Override public String roomCode() { return roomCode; }
        @Override public void reply(ProtocolMessage response) { sent.add(response); }
        @Override public void sendToPlayer(String playerId, ProtocolMessage event) { }
        @Override public void broadcastToRoom(String roomCode, ProtocolMessage event) { }
        ProtocolMessage last() { return sent.getLast(); }
    }
}
