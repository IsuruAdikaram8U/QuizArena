package com.quizarena.client;

import com.quizarena.client.host.HostConsoleController;
import com.quizarena.client.network.TcpQuizClient;
import com.quizarena.client.player.PlayerSessionController;
import com.quizarena.server.ServerConfig;
import com.quizarena.server.ServerMain;
import com.quizarena.server.inspector.NetworkInspectorWindow;
import com.quizarena.udp.UdpConfig;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

public class ClientApp extends Application {
    private static final String LOOPBACK = "127.0.0.1";
    private PlayerSessionController session;
    private HostConsoleController hostConsole;
    private ServerMain.RunningServer localServer;
    private Thread localShutdownHook;
    private Path localCertificate;
    private boolean localInspector;

    @Override
    public void init() throws Exception {
        if (!Boolean.parseBoolean(System.getenv("QUIZ_LOCAL_HOST"))) return;
        var settings = new HashMap<>(System.getenv());
        String certificate = settings.get("QUIZ_LOCAL_PUBLIC_CERT");
        if (certificate == null || !Files.isRegularFile(Path.of(certificate))) {
            throw new IllegalArgumentException("Start the local host with scripts/Start-QuizArena.ps1 to prepare its TLS certificate.");
        }
        localCertificate = Path.of(certificate);
        localInspector = Boolean.parseBoolean(settings.get("QUIZ_LOCAL_INSPECTOR"));
        settings.put("QUIZ_TLS_ENABLED", "true");
        settings.put("QUIZ_TLS_BIND_HOST", LOOPBACK);
        settings.put("QUIZ_TLS_PORT", "0");
        settings.remove("QUIZ_DEV_ROOM");
        localServer = ServerMain.start(ServerConfig.fromEnv(settings), UdpConfig.fromEnv(settings), settings);
        ServerMain.RunningServer started = localServer;
        localShutdownHook = new Thread(started::close, "quiz-local-server-shutdown");
        Runtime.getRuntime().addShutdownHook(localShutdownHook);
        System.out.printf("QuizArena gameplay listening on TCP %d. Local host control is ready on TLS %d.%n",
                localServer.gameplay().server().boundPort(), localServer.secureHost().boundPort());
    }

    @Override
    public void start(Stage stage) throws IOException {
        try {
            var parameters = getParameters();
            boolean hostOnly = parameters != null && parameters.getRaw().contains("--host-console");
            if (localServer != null || hostOnly) openHostConsole(stage);
            else openPlayer(stage);
        } catch (IOException | RuntimeException failure) {
            stop();
            throw failure;
        }
    }

    private void openPlayer(Stage stage) throws IOException {
        var loader = new FXMLLoader(getClass().getResource("/fxml/player/PlayerShell.fxml"));
        Parent root = loader.load();
        session = loader.getController();
        session.bind(new TcpQuizClient());
        stage.setTitle("QuizArena");
        stage.setMinWidth(720);
        stage.setMinHeight(540);
        stage.setScene(new Scene(root, 1000, 690));
        stage.show();
    }

    private void openHostConsole(Stage stage) throws IOException {
        hostConsole = HostConsoleController.load(stage);
        stage.setOnCloseRequest(event -> Platform.exit());
        if (localServer != null) {
            hostConsole.useLocalServer(LOOPBACK, localServer.secureHost().boundPort(), localCertificate);
        }
        hostConsole.show();
        if (localInspector) {
            NetworkInspectorWindow.open(localServer.gameplay().events());
        }
    }

    @Override
    public void stop() {
        try {
            if (hostConsole != null) hostConsole.close();
            if (session != null) session.close();
        } finally {
            if (localShutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(localShutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM shutdown already in progress.
                }
                localShutdownHook = null;
            }
            if (localServer != null) {
                localServer.close();
                localServer = null;
            }
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
