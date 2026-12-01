package com.quizarena.client.quiz;

import com.quizarena.client.UiTransitions;
import com.quizarena.protocol.ProtocolMessage;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;

import java.util.Map;
import java.util.Objects;

import static com.quizarena.protocol.MessageTypes.*;

/** FXML entry point. Bind after JOIN_ROOM; close when leaving. One screen instance per joined session. */
public final class QuizScreenController implements AutoCloseable {
    @FXML private Label connectionStatus;
    @FXML private VBox question;
    @FXML private QuestionController questionController;
    @FXML private VBox buzzer;
    @FXML private BuzzerController buzzerController;
    @FXML private VBox leaderboard;
    @FXML private LeaderboardController leaderboardController;
    private AutoCloseable subscription;
    private String roomCode;
    private String playerId;
    private String activeRound;
    private boolean closed;
    private boolean connected;
    private boolean roundOpen;

    public void bind(QuizClientPort client, String roomCode, String playerId) {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("Bind on the JavaFX thread");
        if (subscription != null || closed) throw new IllegalStateException("Screen is already bound or closed");
        this.roomCode = Objects.requireNonNull(roomCode);
        this.playerId = Objects.requireNonNull(playerId);
        questionController.bind(client, roomCode);
        buzzerController.bind(client, roomCode);
        leaderboardController.setCurrentPlayerId(playerId);
        connected = true;
        connectionStatus.setText("Room " + roomCode + " · Waiting for the host");
        subscription = client.subscribe(event -> Platform.runLater(() -> receive(event)));
    }

    /** M2 connection-state listener must call this on the JavaFX thread on disconnect. */
    public void disconnected() {
        connected = false;
        connectionStatus.setText("Disconnected — return to the connection screen to rejoin");
        questionController.setConnected(false);
        buzzerController.setConnected(false);
    }

    private void receive(ProtocolMessage event) {
        if (closed || !connected || !roomCode.equals(event.roomCode())) return;
        Map<String, Object> payload = event.payload();
        switch (event.type()) {
            case QUESTION_STARTED -> {
                activeRound = (String) payload.get("roundId");
                roundOpen = true;
                showBuzzer(false);
                questionController.show(payload, true);
                buzzerController.stop("Buzzer is not open.");
                connectionStatus.setText("Room " + roomCode + " · Question in progress");
                UiTransitions.enter(question);
            }
            case BUZZER_OPENED -> {
                activeRound = (String) payload.get("roundId");
                roundOpen = true;
                showBuzzer(true);
                questionController.show(payload, false);
                buzzerController.open(payload);
                connectionStatus.setText("Room " + roomCode + " · Buzzer round");
                UiTransitions.popIn(buzzer);
                UiTransitions.enter(question);
            }
            case BUZZER_WINNER -> {
                if (!roundOpen || !Objects.equals(activeRound, payload.get("roundId"))) return;
                boolean winner = playerId.equals(payload.get("playerId"));
                String winnerName = payload.get("playerName") instanceof String name ? name : "";
                long remainingMs = payload.get("remainingMs") instanceof Number remaining
                        ? remaining.longValue()
                        : ((Number) payload.get("deadlineEpochMs")).longValue() - System.currentTimeMillis();
                String otherMessage = winnerName.isBlank()
                        ? "Another player won the buzzer."
                        : winnerName + " won the buzzer.";
                buzzerController.stop(winner ? "You won the buzzer!" : otherMessage);
                questionController.allowBuzzerAnswer(activeRound, remainingMs, winner, winnerName);
            }
            case QUESTION_ENDED -> {
                if (!Objects.equals(activeRound, payload.get("roundId"))) return;
                roundOpen = false;
                questionController.end(payload);
                buzzerController.stop("Round ended.");
                showBuzzer(false);
                connectionStatus.setText("Room " + roomCode + " · Waiting for the next round");
            }
            case LEADERBOARD_UPDATED, LEADERBOARD_RESULT -> {
                leaderboardController.show(payload, false);
                UiTransitions.fadeIn(leaderboard);
            }
            case QUIZ_FINISHED -> {
                roundOpen = false;
                boolean persisted = Boolean.TRUE.equals(payload.get("persisted"));
                leaderboardController.show(payload, persisted);
                questionController.finish(persisted);
                buzzerController.stop("Quiz finished.");
                showBuzzer(false);
                connectionStatus.setText(persisted ? "Quiz finished · Results saved" : "Quiz finished");
                UiTransitions.popIn(leaderboard);
            }
            case ROOM_CLOSED -> disconnected();
            default -> { /* M2 routes unrelated lobby/poll messages elsewhere. */ }
        }
    }

    private void showBuzzer(boolean visible) {
        buzzer.setVisible(visible);
        buzzer.setManaged(visible);
    }

    @Override public void close() {
        closed = true;
        connected = false;
        questionController.close();
        buzzerController.close();
        if (subscription != null) {
            try { subscription.close(); }
            catch (Exception failure) { System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not remove quiz event subscription", failure); }
            subscription = null;
        }
    }
}
