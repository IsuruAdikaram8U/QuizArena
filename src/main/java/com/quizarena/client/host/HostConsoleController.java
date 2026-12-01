package com.quizarena.client.host;

import com.quizarena.client.UiTransitions;
import com.quizarena.client.poll.PollResultRow;
import com.quizarena.quiz.QuizDraft;
import com.quizarena.quiz.QuizState;
import com.quizarena.quiz.QuizDraft.QuestionDraft;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.css.PseudoClass;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.skin.ComboBoxListViewSkin;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Owns the host window and projects acknowledged TLS commands onto its controls. */
public final class HostConsoleController implements AutoCloseable {
    private static final PseudoClass ONLINE = PseudoClass.getPseudoClass("online");
    private static final PseudoClass ERROR = PseudoClass.getPseudoClass("error");
    private static final PseudoClass POLL_CLOSED = PseudoClass.getPseudoClass("closed");
    private static final PseudoClass ACTIVE = PseudoClass.getPseudoClass("active");
    private static final PseudoClass LIVE = PseudoClass.getPseudoClass("live");
    private static final PseudoClass CALLOUT = PseudoClass.getPseudoClass("callout");
    private static final PseudoClass COMPACT = PseudoClass.getPseudoClass("compact");
    private static final int MAX_POLL_OPTIONS = 26;

    private enum Tab { QUIZ, POLL, PLAYERS, SCORES }

    private record PollOptionInput(TextField text, Button remove) {}
    private record SignInResult(HostControlClient.Identity identity,
                                List<HostControlClient.QuestionChoice> bank,
                                HostControlClient.ActiveRoom activeRoom) {}

    @FunctionalInterface
    private interface Command<T> {
        T send() throws Exception;
    }

    @FXML private HBox headerBar;
    @FXML private Label hostBadge;
    @FXML private HBox navBar;
    @FXML private Button tabQuiz;
    @FXML private Button tabPoll;
    @FXML private Button tabPlayers;
    @FXML private Button tabScores;
    @FXML private ScrollPane signInPage;
    @FXML private VBox workspacePage;
    @FXML private Button connectionToggle;
    @FXML private VBox connectionDetails;
    @FXML private HBox roomEmptyState;
    @FXML private HBox roomActiveState;
    @FXML private VBox quizPage;
    @FXML private VBox quizBody;
    @FXML private VBox pollPage;
    @FXML private VBox pollBody;
    @FXML private VBox playersPage;
    @FXML private VBox scoresPage;

    @FXML private VBox credentials;
    @FXML private VBox pollFields;
    @FXML private VBox pollComposer;

    @FXML private TextField hostAddress;
    @FXML private TextField tlsPort;
    @FXML private TextField serverCertificate;
    @FXML private TextField hostName;
    @FXML private PasswordField hostPassword;
    @FXML private Button signIn;
    @FXML private Button disconnect;
    @FXML private Button createRoom;
    @FXML private Button endQuestion;
    @FXML private Button closeRoom;
    @FXML private Button finishSession;
    @FXML private Button copyRoomCode;
    @FXML private Label roomCode;
    @FXML private VBox pendingJoinsCard;
    @FXML private Label pendingCountLabel;
    @FXML private VBox pendingJoinsList;
    @FXML private VBox announcementBody;
    @FXML private TextField announcementInput;
    @FXML private Button sendAnnouncement;
    @FXML private Label lastAnnouncement;
    @FXML private VBox playersCard;
    @FXML private Label playerCountLabel;
    @FXML private VBox playerList;
    @FXML private VBox leaderboardCard;
    @FXML private Label leaderboardTitle;
    @FXML private Label leaderboardNote;
    @FXML private VBox leaderboardRows;
    @FXML private Label connectionState;
    @FXML private Label feedback;
    @FXML private TextArea pollQuestion;
    @FXML private VBox pollOptions;
    @FXML private Button addPollOption;
    @FXML private Button startPoll;
    @FXML private Button closePoll;
    @FXML private Button newPoll;
    @FXML private VBox pollChart;
    @FXML private VBox pollBars;
    @FXML private Label pollChartQuestion;
    @FXML private Label pollChartPhase;
    @FXML private Label pollChartTotal;
    @FXML private ComboBox<HostControlClient.QuestionChoice> savedQuestions;
    @FXML private TextArea questionText;
    @FXML private TextField optionA;
    @FXML private TextField optionB;
    @FXML private TextField optionC;
    @FXML private TextField optionD;
    @FXML private ComboBox<String> correctAnswer;
    @FXML private TextField questionPoints;
    @FXML private TextField questionSeconds;
    @FXML private CheckBox includeBuzzer;
    @FXML private Label buzzerHint;
    @FXML private Button newQuestion;
    @FXML private Button deleteQuestion;
    @FXML private Button saveQuestion;
    @FXML private Button sendQuestion;
    @FXML private Label roomActivity;
    @FXML private Label quizHintBanner;
    @FXML private Label pollHintBanner;
    @FXML private VBox questionFields;
    @FXML private VBox signInCard;
    @FXML private Button refreshBank;


    private final ExecutorService network =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("quiz-host-console").factory());
    private final Timeline heartbeat = new Timeline(new KeyFrame(Duration.seconds(1), event -> ping()));
    private Stage window;
    private HostControlClient client;
    private HostControlClient.Endpoint lastEndpoint;
    private String lastHostId;
    private String room;
    private String poll;
    private String chartPollId;
    private final List<PollOptionInput> pollInputs = new ArrayList<>();
    private final Map<String, PollResultRow> pollRows = new LinkedHashMap<>();
    private QuizState quizState = QuizState.LOBBY;
    private long remainingMs;
    private int answeredCount;
    private int participantCount;
    private String buzzerWinnerName = "";
    private List<HostControlClient.PlayerInfo> activePlayers = List.of();
    private List<HostControlClient.PendingJoinInfo> pendingJoins = List.of();
    private List<HostControlClient.Standing> activeLeaderboard = List.of();
    private String editingQuestionId;
    private boolean hasQuestions;
    private boolean loadingBank;
    private long lastHeartbeat;

    private boolean signedIn;
    private boolean busy;
    private boolean pingPending;
    private boolean closed;
    private boolean showConnectionDetails = true;
    private boolean compactHeader;
    private Tab activeTab = Tab.QUIZ;

    public static HostConsoleController load(Stage window) throws IOException {
        var loader = new FXMLLoader(HostConsoleController.class.getResource("/fxml/host/HostConsole.fxml"));
        var scene = new Scene(loader.load(), 1080, 740);
        HostConsoleController controller = loader.getController();
        window.setTitle("QuizArena · Host Console");
        window.setMinWidth(660);
        window.setMinHeight(560);
        window.setScene(scene);
        controller.window = window;
        scene.widthProperty().addListener((obs, oldW, newW) -> controller.updateCompactHeader(newW.doubleValue()));
        controller.updateCompactHeader(scene.getWidth());
        return controller;
    }

    private void updateCompactHeader(double width) {
        boolean narrow = width > 0 && width < 920;
        if (narrow == compactHeader) return;
        compactHeader = narrow;
        headerBar.pseudoClassStateChanged(COMPACT, narrow);
        hostBadge.setVisible(!narrow);
        render();
    }

    public void show() {
        window.show();
        window.toFront();
        if (!signedIn && !hostName.getText().isBlank()) {
            Platform.runLater(hostPassword::requestFocus);
        }
    }

    public void useLocalServer(String host, int port, Path certificate) {
        hostAddress.setText(host);
        tlsPort.setText(Integer.toString(port));
        serverCertificate.setText(certificate.toAbsolutePath().toString());
        hostName.setText("host-admin");
        showConnectionDetails = false;
        render();
    }

    @FXML private void initialize() {
        for (var node : List.of(hostBadge, navBar, signInPage, workspacePage, connectionDetails, roomEmptyState, roomActiveState,
                quizPage, quizHintBanner, pollPage, pollHintBanner, playersPage, scoresPage,
                pendingJoinsCard, lastAnnouncement, signInCard, createRoom, endQuestion, closeRoom, copyRoomCode, finishSession,
                buzzerHint, pollComposer, pollChart, closePoll, newPoll, disconnect)) {
            node.managedProperty().bind(node.visibleProperty());
        }
        resetPollComposer();
        renderPlayers();
        renderPendingJoins();
        renderLeaderboard();
        buzzerHint.visibleProperty().bind(includeBuzzer.selectedProperty());
        correctAnswer.getItems().setAll(QuizDraft.OPTION_IDS);
        correctAnswer.setButtonCell(promptCell("Select A–D"));
        savedQuestions.setButtonCell(promptCell("Choose a saved question"));
        savedQuestions.setVisibleRowCount(5);
        savedQuestions.setOnShowing(event -> sizeBankPopup());
        savedQuestions.valueProperty().addListener((property, old, selected) -> {
            if (!loadingBank && selected != null) loadQuestion(selected);
        });
        heartbeat.setCycleCount(Timeline.INDEFINITE);
        heartbeat.play();
        render();
    }

    @FXML private void toggleConnectionDetails() {
        showConnectionDetails = !showConnectionDetails;
        render();
        if (showConnectionDetails) UiTransitions.fadeIn(connectionDetails);
    }

    @FXML private void showQuizTab() { selectTab(Tab.QUIZ); }
    @FXML private void showPollTab() { selectTab(Tab.POLL); }
    @FXML private void showPlayersTab() { selectTab(Tab.PLAYERS); }
    @FXML private void showScoresTab() { selectTab(Tab.SCORES); }

    private void selectTab(Tab tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        render();
        UiTransitions.enter(activeTabNode());
    }

    private VBox activeTabNode() {
        return switch (activeTab) {
            case QUIZ -> quizPage;
            case POLL -> pollPage;
            case PLAYERS -> playersPage;
            case SCORES -> scoresPage;
        };
    }


    @FXML private void chooseCertificate() {
        var chooser = new FileChooser();
        chooser.setTitle("Choose the server's public certificate");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("X.509 certificates", "*.cer", "*.crt", "*.pem"));
        var file = chooser.showOpenDialog(serverCertificate.getScene().getWindow());
        if (file != null) serverCertificate.setText(file.getAbsolutePath());
    }

    @FXML private void signIn() {
        String address = hostAddress.getText().strip();
        String username = hostName.getText().strip();
        String certificate = serverCertificate.getText().strip();
        if (address.isEmpty() || username.isEmpty() || certificate.isEmpty() || hostPassword.getText().isEmpty()) {
            status("Enter the server address, public certificate, username and password.", true);
            return;
        }
        HostControlClient.Endpoint endpoint;
        Path certificatePath;
        try {
            endpoint = new HostControlClient.Endpoint(address, number(tlsPort, "TLS port", 65_535));
            certificatePath = Path.of(certificate);
        } catch (InvalidPathException failure) {
            status("Choose a valid public certificate file.", true);
            return;
        } catch (IllegalArgumentException failure) {
            status(failure.getMessage(), true);
            return;
        }
        char[] password = hostPassword.getText().toCharArray();
        hostPassword.clear();
        var connection = new HostControlClient();
        client = connection;
        submit("Authenticating over TLS…", () -> {
            try {
                var identity = connection.login(endpoint, certificatePath, username, password);
                var bank = connection.listQuestions();
                var activeRoom = connection.findActiveRoom();
                return new SignInResult(identity, bank, activeRoom);
            } finally {
                Arrays.fill(password, '\0');
            }
        }, result -> {
            var identity = result.identity();
            if (!endpoint.equals(lastEndpoint) || !identity.id().equals(lastHostId)) {
                clearRoom();
                setBankChoices(List.of());
                newQuestion();
            }
            lastEndpoint = endpoint;
            lastHostId = identity.id();
            signedIn = true;
            setBankChoices(result.bank());
            if (result.activeRoom() != null) {
                room = result.activeRoom().roomCode();
                applyActivity(result.activeRoom().activity(), false);
                status("Reconnected to your open room " + room + ".", false);
            } else {
                if (room != null) clearRoom();
                status("Signed in. Create a room or prepare a question.", false);
            }
        });
    }

    @FXML private void disconnect() {
        dropConnection();
        status("Disconnected from the secure host server.", false);
        render();
    }

    @FXML private void createRoom() {
        submit("Creating room…", client::createRoom, code -> {
            room = code;
            renderPlayers();
            status("Share room code " + room + " with your players.", false);
        });
    }

    @FXML private void copyRoomCode() {
        if (room == null) return;
        var content = new ClipboardContent();
        content.putString(room);
        boolean copied = Clipboard.getSystemClipboard().setContent(content);
        status(copied ? "Room code " + room + " copied." : "Could not copy the room code. Try again.", !copied);
    }

    @FXML private void closeRoom() {
        String code = room;
        boolean saveResults = hasQuestions && quizState != QuizState.FINISHED;
        if (saveResults) {
            var confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    "Save the final scores and close this room?", ButtonType.CANCEL, ButtonType.OK);
            confirm.initOwner(window);
            confirm.setTitle("Close room");
            confirm.setHeaderText(null);
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        }
        submit("Closing room…", () -> {
            if (saveResults) client.finishQuiz(code);
            client.closeRoom(code);
            return null;
        }, ignored -> {
            clearRoom();
            status(saveResults ? "Results saved. Room closed." : "Room closed.", false);
        });
    }


    @FXML private void finishSession() {
        String code = room;
        submit("Saving scores…", () -> {
            client.finishQuiz(code);
            return null;
        }, ignored -> {
            quizState = QuizState.FINISHED;
            activeTab = Tab.SCORES;
            status("Final scores saved and shown to students.", false);
        });
    }

    @FXML private void endQuestion() {
        String code = room;
        if (code == null) return;
        submit("Ending question…", () -> {
            client.endQuestion(code);
            return null;
        }, ignored -> {
            quizState = QuizState.QUESTION_REVIEW;
            remainingMs = 0;
            buzzerWinnerName = "";
            status("Question ended early.", false);
        });
    }

    private void kickPlayer(HostControlClient.PlayerInfo player) {
        String code = room;
        if (code == null || !signedIn || busy) return;
        var kickButton = new ButtonType("Kick", ButtonBar.ButtonData.OK_DONE);
        var confirm = new Alert(Alert.AlertType.CONFIRMATION,
                player.name() + " will be removed from the room and will need your approval to rejoin.",
                ButtonType.CANCEL, kickButton);
        confirm.initOwner(window);
        confirm.setTitle("Kick player");
        confirm.setHeaderText("Remove " + player.name() + " from room " + code + "?");
        if (confirm.showAndWait().orElse(ButtonType.CANCEL) != kickButton) return;
        submit("Removing " + player.name() + "…", () -> client.kickPlayer(code, player.id()), removedName -> {
            activePlayers = activePlayers.stream().filter(p -> !p.id().equals(player.id())).toList();
            renderPlayers();
            status("Removed " + removedName + " from the room. Rejoining will require your approval.", false);
        });
    }

    private void approveRejoin(HostControlClient.PendingJoinInfo request) {
        String code = room;
        if (code == null || !signedIn || busy) return;
        submit("Admitting " + request.playerName() + "…", () -> client.approveRejoin(code, request.requestId()), name -> {
            pendingJoins = pendingJoins.stream().filter(p -> !p.requestId().equals(request.requestId())).toList();
            renderPendingJoins();
            status("Approved " + name + " to rejoin the room.", false);
        });
    }

    private void denyRejoin(HostControlClient.PendingJoinInfo request) {
        String code = room;
        if (code == null || !signedIn || busy) return;
        submit("Denying " + request.playerName() + "…", () -> client.denyRejoin(code, request.requestId()), name -> {
            pendingJoins = pendingJoins.stream().filter(p -> !p.requestId().equals(request.requestId())).toList();
            renderPendingJoins();
            status("Denied rejoin request from " + name + ".", false);
        });
    }

    @FXML private void sendAnnouncement() {
        String code = room;
        if (code == null || !signedIn || busy) return;
        String message = announcementInput.getText().strip();
        if (message.isEmpty()) {
            status("Enter an announcement message to send to students.", true);
            return;
        }
        submit("Sending announcement…", () -> {
            client.sendAnnouncement(code, message);
            return message;
        }, sent -> {
            announcementInput.clear();
            lastAnnouncement.setText("Sent to room " + code + ": \"" + sent + "\"");
            lastAnnouncement.setVisible(true);
            UiTransitions.fadeIn(lastAnnouncement);
            status("Announcement sent to students in room " + code + ".", false);
        });
    }

    @FXML private void deleteQuestion() {
        String id = editingQuestionId;
        if (id == null) return;
        submit("Deleting question…", () -> {
            client.deleteQuestion(id);
            return null;
        }, ignored -> {
            newQuestion();
            loadBank("Question deleted.");
        });
    }

    @FXML private void startPoll() {
        String question = pollQuestion.getText().strip();
        var options = pollInputs.stream().map(input -> input.text().getText().strip()).toList();
        if (question.isEmpty() || options.stream().anyMatch(String::isEmpty)) {
            status("Enter a poll question and fill in each option.", true);
            return;
        }
        var choices = new LinkedHashMap<String, String>();
        for (int index = 0; index < options.size(); index++) {
            choices.put(Character.toString('A' + index), options.get(index));
        }
        submit("Starting poll…", () -> client.startPoll(room, question, choices), id -> {
            poll = id;
            activeTab = Tab.POLL;
            showPollChart(id, question, choices);
            status("Poll open. Players can vote now.", false);
        });
    }

    @FXML private void closePoll() {
        submit("Closing poll…", () -> client.closePoll(room, poll), counts -> {
            poll = null;
            updatePollChart(counts);
            pollChartState("Final results", true);
            status("Poll closed.", false);
        });
    }

    @FXML private void newPoll() {
        clearPollChart();
        resetPollComposer();
        render();
        pollQuestion.requestFocus();
    }

    @FXML private void addPollOption() {
        if (pollInputs.size() >= MAX_POLL_OPTIONS) return;
        var input = appendPollOption();
        refreshPollInputs();
        input.text().requestFocus();
    }

    private PollOptionInput appendPollOption() {
        var text = new TextField();
        HBox.setHgrow(text, Priority.ALWAYS);
        text.setMinWidth(0);
        var remove = new Button("×");
        remove.getStyleClass().addAll("quiet-button", "poll-remove");
        var row = new HBox(7, text, remove);
        row.setAlignment(Pos.CENTER_LEFT);
        var input = new PollOptionInput(text, remove);
        remove.setOnAction(event -> {
            if (pollInputs.size() <= 2) return;
            pollInputs.remove(input);
            pollOptions.getChildren().remove(row);
            refreshPollInputs();
        });
        pollInputs.add(input);
        pollOptions.getChildren().add(row);
        return input;
    }

    private void refreshPollInputs() {
        for (int index = 0; index < pollInputs.size(); index++) {
            var input = pollInputs.get(index);
            int number = index + 1;
            input.text().setId("pollOption" + number);
            input.text().setPromptText("Option " + number);
            input.text().setAccessibleText("Poll option " + number);
            input.remove().setId("removePollOption" + number);
            input.remove().setAccessibleText("Remove poll option " + number);
            input.remove().setDisable(pollInputs.size() <= 2);
        }
        addPollOption.setDisable(pollInputs.size() >= MAX_POLL_OPTIONS);
    }

    private void resetPollComposer() {
        pollQuestion.clear();
        pollInputs.clear();
        pollOptions.getChildren().clear();
        appendPollOption();
        appendPollOption();
        refreshPollInputs();
    }

    private void showPollChart(String id, String question, Map<String, String> options) {
        clearPollChart();
        chartPollId = id;
        pollChartQuestion.setText(question);
        options.forEach((option, label) -> {
            var title = new Label(label);
            title.getStyleClass().add("poll-result-title");
            var row = new PollResultRow(option, title);
            pollRows.put(option, row);
            pollBars.getChildren().add(row);
        });
        pollChartTotal.setText("0 votes counted");
        pollChartState("Live results", false);
    }

    private void updatePollChart(Map<?, ?> counts) {
        if (!counts.keySet().equals(pollRows.keySet())
                || counts.values().stream().anyMatch(count -> !(count instanceof Integer votes) || votes < 0)) return;
        long total = counts.values().stream().mapToLong(count -> (Integer) count).sum();
        pollChartTotal.setText(PollResultRow.voteCount(total) + " counted");
        pollRows.forEach((id, row) -> row.update((Integer) counts.get(id), total));
    }

    private void pollChartState(String label, boolean closed) {
        pollChartPhase.setText(label);
        pollChartPhase.pseudoClassStateChanged(POLL_CLOSED, closed);
    }

    private void clearPollChart() {
        chartPollId = null;
        pollRows.clear();
        pollBars.getChildren().clear();
    }

    @FXML private void newQuestion() {
        editingQuestionId = null;
        savedQuestions.setValue(null);
        questionText.clear();
        optionA.clear();
        optionB.clear();
        optionC.clear();
        optionD.clear();
        correctAnswer.setValue(null);
        questionPoints.setText("100");
        questionSeconds.setText("20");
        includeBuzzer.setSelected(false);
        if (signedIn) questionText.requestFocus();
    }

    @FXML private void refreshBank() {
        loadBank("Question bank refreshed.");
    }

    private void loadBank(String message) {
        submit("Loading question bank…", client::listQuestions, choices -> {
            setBankChoices(choices);
            status(message, false);
        });
    }

    private void setBankChoices(List<HostControlClient.QuestionChoice> choices) {
        loadingBank = true;
        try {
            savedQuestions.getItems().setAll(choices);
            savedQuestions.setValue(choices.stream().filter(choice -> choice.id().equals(editingQuestionId))
                    .findFirst().orElse(null));
        } finally {
            loadingBank = false;
        }
    }

    private void loadQuestion(HostControlClient.QuestionChoice choice) {
        submit("Loading question…", () -> client.getQuestion(choice.id()), draft -> {
            editingQuestionId = choice.id();
            questionText.setText(draft.text());
            optionA.setText(draft.options().get("A"));
            optionB.setText(draft.options().get("B"));
            optionC.setText(draft.options().get("C"));
            optionD.setText(draft.options().get("D"));
            correctAnswer.setValue(draft.correctOption());
            questionPoints.setText(Integer.toString(draft.points()));
            questionSeconds.setText(Integer.toString(draft.durationSeconds()));
            includeBuzzer.setSelected(false);
            status("Question loaded. Edit it or send it to this room.", false);
        });
    }

    private QuestionDraft draft() {
        try {
            return new QuestionDraft(questionText.getText(),
                    Map.of("A", optionA.getText(), "B", optionB.getText(), "C", optionC.getText(), "D", optionD.getText()),
                    correctAnswer.getValue(), number(questionPoints, "Points", 1_000_000),
                    number(questionSeconds, "Time", 600));
        } catch (IllegalArgumentException failure) {
            status(failure.getMessage(), true);
            return null;
        }
    }

    @FXML private void saveQuestion() {
        QuestionDraft question = draft();
        if (question == null) return;
        String questionId = editingQuestionId;
        submit("Saving question…", () -> client.saveQuestion(questionId, question), saved -> {
            editingQuestionId = saved;
            loadBank("Question saved.");
        });
    }

    @FXML private void sendQuestion() {
        QuestionDraft question = draft();
        if (question == null) return;
        String code = room;
        boolean buzzer = includeBuzzer.isSelected();
        submit("Sending question…", () -> {
            client.sendQuestion(code, question, buzzer);
            return null;
        }, ignored -> {
            quizState = buzzer ? QuizState.BUZZER_OPEN : QuizState.QUESTION_OPEN;
            hasQuestions = true;
            newQuestion();
            status(buzzer ? "Buzzer question sent." : "Question sent.", false);
        });
    }


    private <T> void submit(String message, Command<T> action, Consumer<T> onSuccess) {
        busy = true;
        status(message, false);
        render();
        network.execute(() -> {
            try {
                T result = action.send();
                Platform.runLater(() -> complete(() -> onSuccess.accept(result)));
            } catch (Exception failure) {
                Platform.runLater(() -> complete(() -> onFailure(failure)));
            }
        });
    }

    private void complete(Runnable update) {
        if (closed) return;
        busy = false;
        update.run();
        render();
    }

    private void ping() {
        if (closed || !signedIn || busy || pingPending || window == null || !window.isShowing()) return;
        if (room == null && System.nanoTime() - lastHeartbeat < java.util.concurrent.TimeUnit.SECONDS.toNanos(4)) return;
        lastHeartbeat = System.nanoTime();
        var session = client;
        String code = room;
        pingPending = true;
        network.execute(() -> {
            try {
                HostControlClient.RoomActivity activity;
                if (code == null) {
                    session.ping();
                    activity = null;
                } else {
                    activity = session.activity(code);
                }
                Platform.runLater(() -> {
                    pingPending = false;
                    if (activity != null && !closed && !busy && client == session && Objects.equals(room, code)) {
                        applyActivity(activity, true);
                        render();
                    }
                });
            } catch (Exception failure) {
                Platform.runLater(() -> {
                    pingPending = false;
                    if (!closed && !busy && client == session && Objects.equals(room, code)) {
                        onFailure(failure);
                        render();
                    }
                });
            }
        });
    }

    private void applyActivity(HostControlClient.RoomActivity activity, boolean notifyPending) {
        quizState = activity.state();
        hasQuestions = activity.hasQuestions();
        remainingMs = activity.remainingMs();
        answeredCount = activity.answeredCount();
        participantCount = activity.participantCount();
        buzzerWinnerName = activity.buzzerWinnerName();
        if (!activePlayers.equals(activity.players())) {
            activePlayers = activity.players();
            renderPlayers();
        }
        if (!pendingJoins.equals(activity.pendingJoins())) {
            int previousPending = pendingJoins.size();
            pendingJoins = activity.pendingJoins();
            renderPendingJoins();
            if (notifyPending && pendingJoins.size() > previousPending && activeTab != Tab.PLAYERS) {
                String who = pendingJoins.getLast().playerName();
                status("Rejoin request from " + who + " — open the Players tab to accept or deny.", false);
            }
        }
        if (!activeLeaderboard.equals(activity.leaderboard())) {
            activeLeaderboard = activity.leaderboard();
            renderLeaderboard();
        }
        String previousPoll = poll;
        poll = activity.pollId();
        if (poll != null) {
            if (!poll.equals(chartPollId)) {
                String title = activity.pollQuestion().isBlank() ? "Current poll" : activity.pollQuestion();
                var options = new LinkedHashMap<String, String>();
                if (!activity.pollOptions().isEmpty()) {
                    activity.pollOptions().entrySet().stream()
                            .sorted(Map.Entry.comparingByKey())
                            .forEach(e -> options.put(e.getKey(), e.getValue()));
                } else {
                    activity.counts().keySet().stream().map(String.class::cast).sorted()
                            .forEach(id -> options.put(id, "Option " + id));
                }
                showPollChart(poll, title, options);
            }
            updatePollChart(activity.counts());
        } else if (previousPoll != null) {
            pollChartState("Last received results", true);
        }
    }

    private void onFailure(Exception failure) {
        if (failure instanceof HostControlClient.Rejected rejected) {
            if (!signedIn) dropConnection();
            if ("ROOM_NOT_FOUND".equals(rejected.code())) clearRoom();
            status(rejected.getMessage(), true);
        } else if (failure instanceof IllegalArgumentException) {
            status("The command is too large or contains invalid values. Check your inputs.", true);
        } else {
            boolean wasSignedIn = signedIn;
            dropConnection();
            if (failure instanceof SSLHandshakeException || failure instanceof GeneralSecurityException) {
                showConnectionDetails = true;
                status("Certificate verification failed. Choose the server's public certificate and use its hostname or IP.", true);
            } else if (failure instanceof NoSuchFileException) {
                showConnectionDetails = true;
                status("The public certificate file could not be found.", true);
            } else if (wasSignedIn) {
                status("Host connection lost. Sign in again as the same host and verify the last action before retrying.", true);
            } else if (failure instanceof SocketTimeoutException) {
                showConnectionDetails = true;
                status("The secure server did not respond in time. Check the server address and TLS port.", true);
            } else {
                showConnectionDetails = true;
                status("Could not connect to the secure host server. Check the address, TLS port and certificate file.", true);
            }
        }
    }

    private boolean questionIsOpen() {
        return quizState == QuizState.QUESTION_OPEN || quizState == QuizState.BUZZER_OPEN
                || quizState == QuizState.BUZZER_AWAITING_ANSWER;
    }

    private void render() {
        boolean ready = signedIn && !busy;
        boolean inRoom = ready && room != null;
        boolean available = inRoom && !questionIsOpen() && poll == null;

        // Stage 1 (Sign-in) vs Stage 2 (Signed-in workspace)
        boolean stageChanged = workspacePage.isVisible() != signedIn;
        signInPage.setVisible(!signedIn);
        signInCard.setVisible(!signedIn);
        workspacePage.setVisible(signedIn);
        navBar.setVisible(signedIn);
        disconnect.setVisible(signedIn);
        if (stageChanged) {
            UiTransitions.enter(signedIn ? workspacePage : signInCard);
        }

        credentials.setDisable(!ready && (signedIn || busy));
        signIn.setDisable(signedIn || busy);
        disconnect.setDisable(!ready);

        connectionDetails.setVisible(showConnectionDetails);
        String endpointSummary = hostAddress.getText().isBlank() ? "" : " · " + hostAddress.getText().strip()
                + ":" + tlsPort.getText().strip();
        connectionToggle.setText((showConnectionDetails ? "▾" : "▸") + " Advanced: Server & TLS" + endpointSummary);

        // Persistent top room bar
        boolean roomBarChanged = roomActiveState.isVisible() != (room != null);
        roomEmptyState.setVisible(room == null);
        roomActiveState.setVisible(room != null);
        quizBody.setDisable(!available);
        pollBody.setDisable(room == null || !ready || questionIsOpen());
        if (signedIn && roomBarChanged) {
            UiTransitions.fadeIn(room != null ? roomActiveState : roomEmptyState);
            if (room != null) {
                UiTransitions.fadeIn(activeTab == Tab.POLL ? pollBody : quizBody);
            }
        }
        createRoom.setVisible(room == null);
        createRoom.setDisable(!ready);
        endQuestion.setVisible(room != null && questionIsOpen());
        endQuestion.setDisable(!inRoom || !questionIsOpen());
        closeRoom.setVisible(room != null);
        closeRoom.setDisable(!available);
        finishSession.setVisible(hasQuestions && quizState != QuizState.FINISHED);
        finishSession.setDisable(!available);
        copyRoomCode.setVisible(room != null);
        copyRoomCode.setDisable(!inRoom);

        // Navigation tabs & active page
        quizPage.setVisible(activeTab == Tab.QUIZ);
        pollPage.setVisible(activeTab == Tab.POLL);
        playersPage.setVisible(activeTab == Tab.PLAYERS);
        scoresPage.setVisible(activeTab == Tab.SCORES);
        tabQuiz.pseudoClassStateChanged(ACTIVE, activeTab == Tab.QUIZ);
        tabPoll.pseudoClassStateChanged(ACTIVE, activeTab == Tab.POLL);
        tabPoll.pseudoClassStateChanged(LIVE, poll != null);
        tabPoll.setText(poll != null ? "Live Poll ●" : "Live Poll");
        tabPlayers.pseudoClassStateChanged(ACTIVE, activeTab == Tab.PLAYERS);
        tabPlayers.pseudoClassStateChanged(LIVE, !pendingJoins.isEmpty());
        tabPlayers.setText(pendingJoins.isEmpty()
                ? "Players (" + activePlayers.size() + ")"
                : "Players (" + activePlayers.size() + " · " + pendingJoins.size() + " waiting)");
        tabScores.pseudoClassStateChanged(ACTIVE, activeTab == Tab.SCORES);
        boolean pendingAppeared = !pendingJoinsCard.isVisible() && room != null && !pendingJoins.isEmpty();
        pendingJoinsCard.setVisible(room != null && !pendingJoins.isEmpty());
        pendingJoinsList.setDisable(!inRoom);
        if (pendingAppeared && activeTab == Tab.PLAYERS) {
            UiTransitions.popIn(pendingJoinsCard);
        }

        leaderboardTitle.setText(quizState == QuizState.FINISHED ? "Final leaderboard" : "Live leaderboard");
        leaderboardNote.setText(quizState == QuizState.FINISHED ? "Saved to database" : "Updated after each round");
        pollFields.setDisable(!available);
        startPoll.setDisable(!available);
        boolean pollViewChanged = pollChart.isVisible() != (chartPollId != null);
        pollComposer.setVisible(chartPollId == null);
        pollChart.setVisible(chartPollId != null);
        if (pollViewChanged && activeTab == Tab.POLL) {
            UiTransitions.enter(chartPollId != null ? pollChart : pollComposer);
        }
        closePoll.setVisible(poll != null);
        closePoll.setDisable(!inRoom || poll == null);
        newPoll.setVisible(poll == null);
        newPoll.setDisable(!available);
        questionFields.setDisable(!ready);
        savedQuestions.setDisable(!ready || savedQuestions.getItems().isEmpty());
        newQuestion.setDisable(!ready);
        deleteQuestion.setDisable(!ready || editingQuestionId == null);
        refreshBank.setDisable(!ready);
        saveQuestion.setDisable(!ready);
        sendQuestion.setDisable(!available);
        String qHint = quizSendHint();
        quizHintBanner.setVisible(!qHint.isEmpty());
        if (!qHint.isEmpty()) {
            quizHintBanner.setText("ℹ  " + qHint);
            quizHintBanner.pseudoClassStateChanged(CALLOUT, true);
        }
        String pHint = pollHint();
        pollHintBanner.setVisible(!pHint.isEmpty());
        if (!pHint.isEmpty()) {
            pollHintBanner.setText("ℹ  " + pHint);
            pollHintBanner.pseudoClassStateChanged(CALLOUT, true);
        }
        String connectedText = compactHeader ? "TLS 1.3" : "TLS 1.3 connected";
        connectionState.setText(busy ? "Working…" : signedIn ? connectedText : "Disconnected");
        connectionState.pseudoClassStateChanged(ONLINE, signedIn && !busy);
        roomCode.setText(room == null ? "No room" : room);
        roomActivity.setText(activityText());
        announcementBody.setDisable(!inRoom);
        sendAnnouncement.setDisable(!inRoom);
        playerList.setDisable(!inRoom);
    }

    private void renderPlayers() {
        playerList.getChildren().clear();
        int count = activePlayers.size();
        playerCountLabel.setText(count == 1 ? "1 joined" : count + " joined");
        if (activePlayers.isEmpty()) {
            String hint = room == null
                    ? "Create a room above so students can join."
                    : "Waiting for students to join… Share room code " + room + ".";
            var empty = new Label(hint);
            empty.getStyleClass().add("muted");
            playerList.getChildren().add(empty);
            return;
        }
        for (var player : activePlayers) {
            String initial = player.name().isBlank() ? "?" : player.name().substring(0, 1).toUpperCase();
            var avatar = new Label(initial);
            avatar.getStyleClass().add("host-avatar");
            var name = new Label(player.name());
            name.getStyleClass().add("host-roster-name");
            var spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            var kick = new Button("Kick");
            kick.getStyleClass().addAll("quiet-button", "host-kick-button", "host-danger-button");
            kick.setOnAction(event -> kickPlayer(player));
            var row = new HBox(10, avatar, name, spacer, kick);
            row.setAlignment(Pos.CENTER_LEFT);
            row.getStyleClass().add("host-roster-row");
            playerList.getChildren().add(row);
        }
    }

    private void renderPendingJoins() {
        pendingJoinsList.getChildren().clear();
        int count = pendingJoins.size();
        pendingCountLabel.setText(count == 1 ? "1 waiting" : count + " waiting");
        for (var request : pendingJoins) {
            String initial = request.playerName().isBlank() ? "?" : request.playerName().substring(0, 1).toUpperCase();
            var avatar = new Label(initial);
            avatar.getStyleClass().add("host-avatar");
            var name = new Label(request.playerName());
            name.getStyleClass().add("host-roster-name");
            var note = new Label("wants to rejoin");
            note.getStyleClass().add("muted");
            var spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            var accept = new Button("Accept");
            accept.getStyleClass().add("host-accept-button");
            accept.setOnAction(event -> approveRejoin(request));
            var deny = new Button("Deny");
            deny.getStyleClass().addAll("quiet-button", "host-kick-button", "host-danger-button");
            deny.setOnAction(event -> denyRejoin(request));
            var row = new HBox(10, avatar, name, note, spacer, accept, deny);
            row.setAlignment(Pos.CENTER_LEFT);
            row.getStyleClass().add("host-pending-row");
            pendingJoinsList.getChildren().add(row);
        }
    }

    private void renderLeaderboard() {
        leaderboardRows.getChildren().clear();
        if (activeLeaderboard.isEmpty()) {
            var empty = new Label("Scores appear here after the first question ends.");
            empty.getStyleClass().add("muted");
            leaderboardRows.getChildren().add(empty);
            return;
        }
        for (var entry : activeLeaderboard) {
            var rankLabel = new Label("#" + entry.rank());
            rankLabel.getStyleClass().add("host-leader-rank-text");
            if (entry.rank() >= 1 && entry.rank() <= 3) {
                rankLabel.getStyleClass().add("host-leader-rank-" + entry.rank());
            }
            var rankBox = new HBox(7);
            rankBox.setAlignment(Pos.CENTER_LEFT);
            rankBox.getStyleClass().add("host-leader-rank");
            var cup = UiTransitions.trophyCup(entry.rank());
            if (cup != null) rankBox.getChildren().add(cup);
            rankBox.getChildren().add(rankLabel);
            var name = new Label(entry.playerName());
            name.getStyleClass().add("host-leader-name");
            var spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            var score = new Label(entry.score() + " pts");
            score.getStyleClass().add("host-leader-score");
            var row = new HBox(10, rankBox, name, spacer, score);
            row.setAlignment(Pos.CENTER_LEFT);
            row.getStyleClass().add("host-leader-row");
            leaderboardRows.getChildren().add(row);
        }
    }

    private String quizSendHint() {
        if (room == null) return "Create a room above to start sending quiz questions to your students.";
        if (poll != null) return "Close the active live poll before sending a question.";
        if (questionIsOpen()) return "A question is currently active. Wait for it to end or click End question now above.";
        return "";
    }

    private String pollHint() {
        if (room == null) return "Create a room above to start a live poll for your students.";
        if (questionIsOpen()) return "Wait for the current question to end before starting a live poll.";
        return "";
    }

    private String activityText() {
        if (room == null) return signedIn ? "Create a room and share its code." : "Sign in to host a room.";
        if (poll != null) return "Poll open";
        long secs = (remainingMs + 999) / 1000;
        String timerSuffix = remainingMs > 0 ? " · " + secs + "s left" : "";
        return switch (quizState) {
            case QUESTION_OPEN -> {
                String progress = participantCount > 0 ? " (" + answeredCount + "/" + participantCount + " answered)" : "";
                yield "Students are answering" + progress + timerSuffix;
            }
            case BUZZER_OPEN -> "Waiting for the first buzz" + timerSuffix;
            case BUZZER_AWAITING_ANSWER -> {
                String who = buzzerWinnerName.isBlank() ? "Buzzer winner" : buzzerWinnerName;
                yield who + " is answering" + timerSuffix;
            }
            case QUESTION_REVIEW -> "Ready for the next question or poll";
            case FINISHED -> "Scores saved · Ready for next quiz or poll";
            default -> "Ready for a question or poll";
        };
    }

    private void clearRoom() {
        room = null;
        poll = null;
        quizState = QuizState.LOBBY;
        hasQuestions = false;
        remainingMs = 0;
        answeredCount = 0;
        participantCount = 0;
        buzzerWinnerName = "";
        activePlayers = List.of();
        pendingJoins = List.of();
        activeLeaderboard = List.of();
        activeTab = Tab.QUIZ;
        renderPlayers();
        renderPendingJoins();
        renderLeaderboard();
        clearPollChart();
        resetPollComposer();
        announcementInput.clear();
        lastAnnouncement.setText("");
        lastAnnouncement.setVisible(false);
    }


    private void dropConnection() {
        signedIn = false;
        if (client != null) client.close();
        client = null;
    }

    private void status(String message, boolean error) {
        feedback.setText(message);
        feedback.pseudoClassStateChanged(ERROR, error);
    }

    private void sizeBankPopup() {
        if (savedQuestions.getSkin() instanceof ComboBoxListViewSkin<?> skin
                && skin.getPopupContent() instanceof ListView<?> listView) {
            int visibleRows = Math.max(1, Math.min(savedQuestions.getItems().size(), 5));
            double cellHeight = 36.0;
            double height = visibleRows * cellHeight + 4.0;
            listView.setFixedCellSize(cellHeight);
            listView.setMinHeight(height);
            listView.setPrefHeight(height);
            listView.setMaxHeight(height);
        }
    }

    private static <T> ListCell<T> promptCell(String prompt) {
        return new ListCell<>() {
            @Override protected void updateItem(T item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(prompt);
                    if (!getStyleClass().contains("combo-prompt")) getStyleClass().add("combo-prompt");
                } else {
                    setText(item.toString());
                    getStyleClass().remove("combo-prompt");
                }
            }
        };
    }

    private static int number(TextField field, String label, int maximum) {
        try {
            int number = Integer.parseInt(field.getText().strip());
            if (number >= 1 && number <= maximum) return number;
        } catch (NumberFormatException ignored) {
            // Report the input range below.
        }
        throw new IllegalArgumentException(label + " must be between 1 and " + maximum + ".");
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        heartbeat.stop();
        hostPassword.clear();
        // Closing the socket also unblocks an in-flight handshake or reply read.
        if (client != null) client.close();
        network.shutdown();
        if (window != null) window.hide();
    }
}
