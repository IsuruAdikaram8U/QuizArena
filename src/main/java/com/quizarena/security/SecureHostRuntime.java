package com.quizarena.security;

import com.quizarena.db.DataSourceFactory;
import com.quizarena.db.DatabaseConfig;
import com.quizarena.db.JdbcHostQuizLibrary;
import com.quizarena.db.JdbcQuizDao;
import com.quizarena.db.JdbcResultDao;
import com.quizarena.metrics.NetworkEventBus;
import com.quizarena.security.tls.SslContextFactory;
import com.quizarena.security.tls.TlsHostCommandHandler;
import com.quizarena.security.tls.TlsHostServer;
import com.quizarena.security.tls.TlsServerConfig;
import com.quizarena.server.MessageDispatcher;
import com.quizarena.server.RoomRegistry;

import java.io.IOException;
import java.sql.SQLException;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/** Fully wired secure host-control runtime: MySQL authentication, TLS, and gameplay routing. */
public final class SecureHostRuntime implements AutoCloseable {
    private final HostCommandCoordinator coordinator;
    private final TlsHostServer server;
    private final Runnable unsubscribeJoin;
    private final Runnable unsubscribeLeave;

    private SecureHostRuntime(HostCommandCoordinator coordinator, TlsHostServer server,
                              Runnable unsubscribeJoin, Runnable unsubscribeLeave) {
        this.coordinator = coordinator;
        this.server = server;
        this.unsubscribeJoin = unsubscribeJoin;
        this.unsubscribeLeave = unsubscribeLeave;
    }

    public static SecureHostRuntime start(Map<String, String> env, RoomRegistry rooms,
                                          MessageDispatcher dispatcher, BiConsumer<String, String> announce)
            throws IOException, SQLException {
        return start(env, rooms, dispatcher, announce, null);
    }

    public static SecureHostRuntime start(Map<String, String> env, RoomRegistry rooms,
                                          MessageDispatcher dispatcher, BiConsumer<String, String> announce,
                                          NetworkEventBus events)
            throws IOException, SQLException {
        Objects.requireNonNull(env, "env");
        var source = DataSourceFactory.create(DatabaseConfig.fromEnv(env));
        // Fail at startup, rather than accepting TLS connections with an unusable database.
        try (var connection = source.getConnection()) {
            if (!connection.isValid(5)) throw new SQLException("MySQL connection validation failed");
        }

        // Validate TLS configuration and key material before mutating gameplay dispatcher state.
        var tlsConfig = TlsServerConfig.fromEnv(env);
        javax.net.ssl.SSLContext sslContext;
        try {
            sslContext = SslContextFactory.serverContext(tlsConfig);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Could not initialize the TLS key material", failure);
        }

        var quizzes = new JdbcQuizDao(source);
        var coordinator = new HostCommandCoordinator(rooms, new JdbcQuizSessionStore(source),
                quizzes::forHost, new JdbcResultDao(source), announce);
        var authenticator = new HostAuthenticator(new JdbcHostRepository(source), new PasswordHasher());
        var library = new HostQuizLibraryCommands(new JdbcHostQuizLibrary(source), coordinator);
        var handler = new TlsHostCommandHandler(authenticator, library);
        var tlsServer = new TlsHostServer(tlsConfig, sslContext, handler, events);
        Runnable unsubscribeJoin = rooms.onJoin(coordinator::playerJoined);
        Runnable unsubscribeLeave = rooms.onLeave(coordinator::playerLeft);
        try {
            tlsServer.start();
            dispatcher.register(coordinator.gameplayTypes(), coordinator.gameplayHandler());
            return new SecureHostRuntime(coordinator, tlsServer, unsubscribeJoin, unsubscribeLeave);
        } catch (IOException | RuntimeException failure) {
            unsubscribeJoin.run();
            unsubscribeLeave.run();
            tlsServer.close();
            coordinator.close();
            throw failure;
        }
    }

    public static boolean isEnabled(Map<String, String> env) {
        String value = env.get("QUIZ_TLS_ENABLED");
        if (value == null || value.isBlank()) return false;
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes" -> true;
            case "false", "0", "no" -> false;
            default -> throw new IllegalArgumentException(
                    "QUIZ_TLS_ENABLED must be true/false, yes/no, or 1/0");
        };
    }

    public int boundPort() {
        return server.boundPort();
    }

    @Override public void close() {
        server.close();
        unsubscribeJoin.run();
        unsubscribeLeave.run();
        coordinator.close();
    }
}
