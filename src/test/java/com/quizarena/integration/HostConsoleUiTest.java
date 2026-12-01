package com.quizarena.integration;

import com.quizarena.client.ClientApp;
import com.quizarena.client.host.HostConsoleController;
import com.quizarena.client.network.TcpQuizClient;
import com.quizarena.db.DataSourceFactory;
import com.quizarena.db.DatabaseConfig;
import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.server.ServerConfig;
import com.quizarena.server.ServerMain;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextInputControl;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;

import static com.quizarena.integration.FullNetworkingIntegrationTest.*;
import static com.quizarena.protocol.MessageTypes.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Starts the actual client application in an isolated JavaFX process and drives the Host Console. */
@EnabledIfSystemProperty(named = "quizarena.uiTests", matches = "true")
@Timeout(105)
public class HostConsoleUiTest {
    @TempDir Path temp;

    @Test
    void keepsTeacherControlsOutOfThePlayerAndValidatesHostSignIn() throws Exception {
        runInChild("smoke", 30);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QUIZ_E2E_DB_URL", matches = ".+")
    void teacherAuthorsAndRunsQuizFromTheUiWithARealPlayerAndMySql() throws Exception {
        runInChild("live", 95);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QUIZ_E2E_DB_URL", matches = ".+")
    void launchesOnlyTheHostConsoleAndAcceptsSeparatePlayers() throws Exception {
        var settings = databaseSettings();
        var keyStore = temp.resolve("local-host.p12");
        var publicCert = temp.resolve("local-server.cer");
        String password = UUID.randomUUID().toString();
        createKeyStore(keyStore, password);
        Files.write(publicCert, certificate(keyStore, password).getEncoded());
        int gameplayPort;
        try (var reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            gameplayPort = reservation.getLocalPort();
        }
        settings.putAll(Map.of("QUIZ_LOCAL_HOST", "true", "QUIZ_LOCAL_PUBLIC_CERT", publicCert.toString(),
                "QUIZ_TLS_KEYSTORE_PATH", keyStore.toString(), "QUIZ_TLS_KEYSTORE_PASSWORD", password,
                "QUIZ_BIND_HOST", "127.0.0.1", "QUIZ_TCP_PORT", Integer.toString(gameplayPort), "QUIZ_DISCOVERY_PORT", "0",
                "QUIZ_HEARTBEAT_PORT", "0", "QUIZ_MULTICAST_PORT", Integer.toString(testUdpConfig().multicastPort())));
        runInChild("local", 45, settings);
    }

    private void runInChild(String scenario, int timeoutSeconds) throws Exception {
        runInChild(scenario, timeoutSeconds, Map.of());
    }

    private void runInChild(String scenario, int timeoutSeconds, Map<String, String> settings) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        if (!Files.isExecutable(java)) java = java.resolveSibling("java.exe");
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path log = temp.resolve(scenario + ".log");
        var builder = new ProcessBuilder(java.toString(), "-cp", classPath, getClass().getName(),
                scenario, temp.toString()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("QUIZ_LOCAL_HOST");
        builder.environment().remove("QUIZ_LOCAL_INSPECTOR");
        builder.environment().putAll(settings);
        Process child = builder.start();
        try {
            assertTrue(child.waitFor(timeoutSeconds, SECONDS), () -> "Host Console scenario timed out: " + log);
            assertEquals(0, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(3, SECONDS);
        }
    }

    public static void main(String[] args) throws Exception {
        var ready = new CompletableFuture<Void>();
        Platform.startup(() -> {
            Platform.setImplicitExit(false);
            ready.complete(null);
        });
        try {
            ready.get(10, SECONDS);
            if ("local".equals(args[0])) {
                localHost();
                return;
            }
            if ("smoke".equals(args[0])) verifyPlayerWindow();
            try (var app = Desktop.open()) {
                if ("smoke".equals(args[0])) {
                    assertTrue(fx(() -> button(app.host(), "createRoom").isDisabled()));
                    assertFalse(fx(() -> button(app.host(), "copyRoomCode").isVisible()));
                    click(app.host(), "signIn");
                    awaitFeedback(app.host(), "Enter the server address");
                } else {
                    live(app.host(), Path.of(args[1]));
                }
            }
        } finally {
            Platform.exit();
        }
    }

    private static void verifyPlayerWindow() throws Exception {
        var app = new ClientApp();
        app.init();
        fx(() -> {
            var stage = new Stage();
            try {
                app.start(stage);
                var view = stage.getScene().getRoot();
                view.applyCss();
                view.layout();
                assertEquals("QuizArena", stage.getTitle());
                assertNull(view.lookup("#hostConsoleButton"));
                assertTrue(button(view, "connectButton").isVisible());
                assertTrue(button(view, "discoverButton").isVisible());
                assertEquals(List.of(stage), Window.getWindows().stream().filter(Window::isShowing).toList());
            } finally {
                app.stop();
                stage.close();
            }
            return null;
        });
    }

    private static void localHost() throws Exception {
        var source = DataSourceFactory.create(DatabaseConfig.fromEnv(databaseSettings()));
        int gameplayPort = Integer.parseInt(System.getenv("QUIZ_TCP_PORT"));
        int tlsPort;
        try (var fixture = new Fixture(source)) {
            long sessionId;
            fixture.provisionHost();
            var app = new ClientApp();
            app.init();
            try {
                Parent host = fx(() -> {
                    var stage = new Stage();
                    app.start(stage);
                    assertEquals("QuizArena · Host Console", stage.getTitle());
                    assertEquals(List.of(stage), Window.getWindows().stream().filter(Window::isShowing).toList());
                    return stage.getScene().getRoot();
                });
                tlsPort = Integer.parseInt(fx(() -> field(host, "tlsPort").getText()));
                assertTrue(tlsPort > 0);
                assertEquals("127.0.0.1", fx(() -> field(host, "hostAddress").getText()));
                assertEquals(System.getenv("QUIZ_LOCAL_PUBLIC_CERT"), fx(() -> field(host, "serverCertificate").getText()));
                enter(host, "hostName", fixture.username);
                signIn(host, fixture.password);
                click(host, "createRoom");
                awaitFeedback(host, "Share room code");
                String room = fx(() -> label(host, "roomCode").getText());
                try (var first = new TcpQuizClient(); var second = new TcpQuizClient()) {
                    String firstId = join(first, gameplayPort, room, "Nimal");
                    String secondId = join(second, gameplayPort, room, "Amaya");
                    assertNotNull(firstId);
                    assertNotNull(secondId);
                    assertNotEquals(firstId, secondId);
                }
                sessionId = sessionId(source, fixture.hostId, room);
            } finally {
                fx(() -> {
                    app.stop();
                    return null;
                });
            }
            fixture.verifyClosed(sessionId);
        }
        for (int port : List.of(gameplayPort, tlsPort)) {
            assertThrows(ConnectException.class, () -> {
                try (var socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
                }
            }, "Closing the app must release the local server listener");
        }
    }

    private static void live(Parent host, Path temp) throws Exception {
        var settings = databaseSettings();
        DataSource source = DataSourceFactory.create(DatabaseConfig.fromEnv(settings));
        String storePassword = UUID.randomUUID().toString();
        Path keyStore = temp.resolve("host-console.p12");
        Path publicCert = temp.resolve("server.cer");
        createKeyStore(keyStore, storePassword);
        Files.write(publicCert, certificate(keyStore, storePassword).getEncoded());
        settings.putAll(Map.of("QUIZ_TLS_ENABLED", "true", "QUIZ_TLS_BIND_HOST", "127.0.0.1", "QUIZ_TLS_PORT", "0",
                "QUIZ_TLS_SOCKET_TIMEOUT_SECONDS", "7",
                "QUIZ_TLS_KEYSTORE_PATH", keyStore.toString(), "QUIZ_TLS_KEYSTORE_PASSWORD", storePassword));
        var config = ServerConfig.defaults().withBindHost("127.0.0.1").withTcpPort(0);
        var events = new LinkedBlockingQueue<ProtocolMessage>();
        try (var fixture = new Fixture(source)) {
            fixture.seed();
            try (var running = ServerMain.start(config, testUdpConfig(), settings);
                 var first = new TcpQuizClient(); var second = new TcpQuizClient();
                 var subscription = first.subscribe(events::add)) {
                enter(host, "tlsPort", Integer.toString(running.secureHost().boundPort()));
                enter(host, "serverCertificate", publicCert.toString());
                enter(host, "hostName", fixture.username);
                enter(host, "hostAddress", "localhost");
                enter(host, "hostPassword", fixture.password);
                click(host, "signIn");
                awaitFeedback(host, "Certificate verification failed");
                enter(host, "hostAddress", "127.0.0.1");
                signIn(host, fixture.password);
                assertTrue(fx(() -> combo(host, "savedQuestions").getItems().isEmpty()));

                click(host, "createRoom");
                awaitFeedback(host, "Share room code");
                String room = fx(() -> label(host, "roomCode").getText());
                click(host, "copyRoomCode");
                awaitFeedback(host, "copied.");
                assertEquals(room, fx(() -> javafx.scene.input.Clipboard.getSystemClipboard().getString()));

                typeQuestion(host, "What is two plus two?");
                click(host, "saveQuestion");
                awaitFeedback(host, "Question saved.");
                click(host, "newQuestion");
                select(host, "savedQuestions", 0);
                awaitFeedback(host, "Question loaded");
                assertEquals("What is two plus two?", fx(() -> field(host, "questionText").getText()));
                enter(host, "questionText", "What is two times two?");
                enter(host, "questionPoints", "120");
                click(host, "saveQuestion");
                awaitFeedback(host, "Question saved.");
                verifySavedQuestion(source, fixture.hostId);
                click(host, "newQuestion");
                select(host, "savedQuestions", 0);
                awaitFeedback(host, "Question loaded");
                assertEquals("120", fx(() -> field(host, "questionPoints").getText()));
                int port = running.gameplay().server().boundPort();
                String alice = join(first, port, room, "Alice");
                expectEvent(events, room, LOBBY_UPDATED);
                String ben = join(second, port, room, "Ben");
                expectEvent(events, room, LOBBY_UPDATED);

                click(host, "sendQuestion");
                var regular = expectEvent(events, room, QUESTION_STARTED);
                assertEquals("What is two times two?", regular.payload().get("text"));
                assertFalse(regular.payload().containsKey("correctOptionId"));
                awaitFeedback(host, "Question sent.");
                assertTrue(fx(() -> button(host, "sendQuestion").isDisabled()));
                assertTrue(fx(() -> button(host, "startPoll").isDisabled()));
                answer(first, room, regular, "A");
                answer(second, room, regular, "B");
                waitForReview(events, room);
                awaitRoomReady(host);

                String firstPoll = runPoll(host, first, events, room, "Which topic first?");
                typeQuestion(host, "First buzzer question");
                click(host, "includeBuzzer");
                assertTrue(fx(() -> label(host, "buzzerHint").isVisible()));
                click(host, "sendQuestion");
                var buzzer = expectEvent(events, room, BUZZER_OPENED);
                playerRequest(first, SUBMIT_ANSWER, SUBMIT_ANSWER_RESULT, room, answerPayload(buzzer, "A"), "QUESTION_CLOSED");
                playerRequest(first, PRESS_BUZZER, PRESS_BUZZER_RESULT, room, round(buzzer), null);
                assertEquals(alice, expectEvent(events, room, BUZZER_WINNER).payload().get("playerId"));
                playerRequest(second, PRESS_BUZZER, PRESS_BUZZER_RESULT, room, round(buzzer), "BUZZER_CLOSED");
                playerRequest(second, SUBMIT_ANSWER, SUBMIT_ANSWER_RESULT, room, answerPayload(buzzer, "A"), "UNAUTHORIZED");
                answer(first, room, buzzer, "A");
                waitForReview(events, room);
                awaitRoomReady(host);

                assertNotEquals(firstPoll, runPoll(host, second, events, room, "Which topic next?"));
                typeQuestion(host, "Second buzzer question");
                click(host, "includeBuzzer");
                click(host, "sendQuestion");
                var secondBuzzer = expectEvent(events, room, BUZZER_OPENED);
                playerRequest(second, PRESS_BUZZER, PRESS_BUZZER_RESULT, room, round(secondBuzzer), null);
                assertEquals(ben, expectEvent(events, room, BUZZER_WINNER).payload().get("playerId"));
                answer(second, room, secondBuzzer, "B");
                waitForReview(events, room);
                awaitRoomReady(host);

                typeQuestion(host, "Last regular question");
                click(host, "sendQuestion");
                var last = expectEvent(events, room, QUESTION_STARTED);
                answer(first, room, last, "C");
                answer(second, room, last, "A");
                waitForReview(events, room);
                awaitRoomReady(host);
                click(host, "finishSession");
                var finished = expectEvent(events, room, QUIZ_FINISHED);
                assertTrue(Boolean.TRUE.equals(finished.payload().get("persisted")));
                assertFalse(finished.payload().containsKey("quizId"));
                awaitFeedback(host, "Final scores saved");
                fixture.quizId = 0;
                fixture.verifyCommitted(sessionId(source, fixture.hostId, room), room,
                        List.of(new Standing(alice, "Alice", 240, 2, 3, 1),
                                new Standing(ben, "Ben", 80, 1, 3, 2)));
                click(host, "closeRoom");
                expectEvent(events, room, ROOM_CLOSED);
                awaitFeedback(host, "Room closed.");
            }
        }
    }

    private static String runPoll(Parent host, TcpQuizClient voter, LinkedBlockingQueue<ProtocolMessage> events,
                                  String room, String question) throws Exception {
        enter(host, "pollQuestion", question);
        assertTrue(fx(() -> button(host, "removePollOption1").isDisabled()));
        enter(host, "pollOption1", "TCP");
        enter(host, "pollOption2", "UDP");
        click(host, "addPollOption");
        enter(host, "pollOption3", "DNS");
        click(host, "addPollOption");
        click(host, "removePollOption4");
        click(host, "startPoll");
        var event = expectEvent(events, room, POLL_STARTED);
        assertEquals(question, event.payload().get("question"));
        assertEquals(Map.of("A", "TCP", "B", "UDP", "C", "DNS"), event.payload().get("options"));
        String poll = (String) event.payload().get("pollId");
        awaitFeedback(host, "Poll open");
        assertEquals("Live results", fx(() -> label(host, "pollChartPhase").getText()));
        assertTrue(fx(() -> button(host, "sendQuestion").isDisabled()));
        playerRequest(voter, SUBMIT_VOTE, SUBMIT_VOTE_RESULT, room, Map.of("pollId", poll, "optionId", "A"), null);
        expectEvent(events, room, POLL_RESULTS);
        awaitText(host, "pollChartTotal", "1 vote counted");
        assertEquals("100%", fx(() -> label(host, "pollShare-A").getText()));
        assertEquals(1.0, fx(() -> ((ProgressBar) host.lookup("#pollMeter-A")).getProgress()), 0.001);
        click(host, "closePoll");
        var closed = expectEvent(events, room, POLL_CLOSED);
        assertEquals(Map.of("A", 1, "B", 0, "C", 0), closed.payload().get("counts"));
        awaitFeedback(host, "Poll closed.");
        assertEquals("Final results", fx(() -> label(host, "pollChartPhase").getText()));
        assertEquals("100%", fx(() -> label(host, "pollShare-A").getText()));
        click(host, "newPoll");
        assertEquals("", fx(() -> field(host, "pollOption1").getText()));
        return poll;
    }

    private static void typeQuestion(Parent host, String text) throws Exception {
        enter(host, "questionText", text);
        enter(host, "optionA", "4");
        enter(host, "optionB", "6");
        enter(host, "optionC", "8");
        enter(host, "optionD", "10");
        enter(host, "questionSeconds", "10");
        select(host, "correctAnswer", 0);
    }

    private static void verifySavedQuestion(DataSource source, long host) throws Exception {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("""
                     SELECT question_text, option_d, correct_option, points, duration_seconds
                     FROM question_bank WHERE created_by = ?
                     """)) {
            query.setLong(1, host);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("What is two times two?", rows.getString("question_text"));
                assertEquals("10", rows.getString("option_d"));
                assertEquals("A", rows.getString("correct_option"));
                assertEquals(120, rows.getInt("points"));
                assertEquals(10, rows.getInt("duration_seconds"));
                assertFalse(rows.next(), "Editing a saved question updates the same row.");
            }
        }
    }

    private static void awaitRoomReady(Parent host) throws Exception {
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        do {
            if (fx(() -> !button(host, "sendQuestion").isDisabled())) return;
            Thread.sleep(30);
        } while (System.nanoTime() < deadline);
        fail("The host was not ready for the next question. " + fx(() -> label(host, "roomActivity").getText()));
    }


    private static void signIn(Parent host, String password) throws Exception {
        enter(host, "hostPassword", password);
        click(host, "signIn");
        awaitFeedback(host, "Signed in.");
        assertEquals("", fx(() -> ((TextInputControl) host.lookup("#hostPassword")).getText()));
    }

    private static void waitForReview(LinkedBlockingQueue<ProtocolMessage> events, String room) throws Exception {
        expectEvent(events, room, QUESTION_ENDED);
        expectEvent(events, room, LEADERBOARD_UPDATED);
    }

    private static Map<String, Object> round(ProtocolMessage event) {
        return Map.of("questionId", event.payload().get("questionId"), "roundId", event.payload().get("roundId"));
    }

    private static Map<String, Object> answerPayload(ProtocolMessage event, String option) {
        var payload = new HashMap<>(round(event));
        payload.put("optionId", option);
        return payload;
    }

    private static void answer(TcpQuizClient player, String room, ProtocolMessage event, String option) throws Exception {
        playerRequest(player, SUBMIT_ANSWER, SUBMIT_ANSWER_RESULT, room, answerPayload(event, option), null);
    }

    private static long sessionId(DataSource source, long host, String room) throws Exception {
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("SELECT id FROM quiz_sessions WHERE host_id = ? AND room_code = ?")) {
            query.setLong(1, host);
            query.setString(2, room);
            query.setQueryTimeout(5);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static void click(Parent view, String id) throws Exception {
        fx(() -> {
            var button = (ButtonBase) view.lookup("#" + id);
            assertFalse(button.isDisabled(), id + " should be enabled");
            button.fire();
            return null;
        });
    }

    private static void enter(Parent view, String id, String value) throws Exception {
        fx(() -> {
            field(view, id).setText(value);
            return null;
        });
    }

    private static void select(Parent view, String id, int index) throws Exception {
        fx(() -> {
            var combo = combo(view, id);
            assertFalse(combo.isDisabled(), id + " should be enabled");
            assertTrue(index < combo.getItems().size(), id + " is missing an expected selection");
            combo.getSelectionModel().select(index);
            return null;
        });
    }

    private static void awaitFeedback(Parent view, String expected) throws Exception {
        awaitText(view, "feedback", expected);
    }

    private static void awaitText(Parent view, String id, String expected) throws Exception {
        long deadline = System.nanoTime() + SECONDS.toNanos(12);
        String actual;
        do {
            actual = fx(() -> label(view, id).getText());
            if (actual.contains(expected)) return;
            Thread.sleep(30);
        } while (System.nanoTime() < deadline);
        fail("Expected '" + id + "' to contain '" + expected + "' but saw '" + actual + "'");
    }

    private static Button button(Parent view, String id) { return (Button) view.lookup("#" + id); }
    private static TextInputControl field(Parent view, String id) { return (TextInputControl) view.lookup("#" + id); }
    private static Label label(Parent view, String id) { return (Label) view.lookup("#" + id); }
    private static ComboBox<?> combo(Parent view, String id) { return (ComboBox<?>) view.lookup("#" + id); }

    private static <T> T fx(Callable<T> action) throws Exception {
        var result = new CompletableFuture<T>();
        Platform.runLater(() -> {
            try {
                result.complete(action.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result.get(8, SECONDS);
    }

    private record Desktop(HostConsoleController controller, Stage hostWindow) implements AutoCloseable {
        static Desktop open() throws Exception {
            return fx(() -> {
                var host = new Stage();
                var controller = HostConsoleController.load(host);
                controller.show();
                Parent hostView = host.getScene().getRoot();
                hostView.applyCss();
                hostView.layout();
                return new Desktop(controller, host);
            });
        }

        Parent host() { return hostWindow.getScene().getRoot(); }

        @Override public void close() throws Exception {
            fx(() -> {
                controller.close();
                return null;
            });
        }
    }
}
