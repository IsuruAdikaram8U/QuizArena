package com.quizarena.security.tls;

import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.security.AuthenticatedHost;
import com.quizarena.security.HostAuthenticator;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

import static com.quizarena.protocol.MessageTypes.*;

/** Enforces login-before-command and binds the verified host identity to one TLS connection. */
public final class TlsHostCommandHandler implements TlsRequestHandler {
    private static final System.Logger LOG = System.getLogger(TlsHostCommandHandler.class.getName());
    private static final int MAX_REQUEST_ID_LENGTH = 128;
    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_PASSWORD_LENGTH = 256;

    private final HostAuthenticator authenticator;
    private final AuthenticatedTlsCommandHandler authenticatedCommands;
    private final LoginAttemptLimiter loginAttempts;

    public TlsHostCommandHandler(HostAuthenticator authenticator,
                                 AuthenticatedTlsCommandHandler authenticatedCommands) {
        this(authenticator, authenticatedCommands, new LoginAttemptLimiter());
    }

    TlsHostCommandHandler(HostAuthenticator authenticator,
                          AuthenticatedTlsCommandHandler authenticatedCommands,
                          LoginAttemptLimiter loginAttempts) {
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.authenticatedCommands = Objects.requireNonNull(authenticatedCommands, "authenticatedCommands");
        this.loginAttempts = Objects.requireNonNull(loginAttempts, "loginAttempts");
    }

    @Override
    public void handle(ProtocolMessage request, TlsSessionContext session) throws Exception {
        if (!validRequestId(request.requestId())) {
            session.send(error(responseType(request.type()), request.requestId(), request.roomCode(),
                    "BAD_REQUEST", "A valid requestId is required"));
            return;
        }
        if (HOST_LOGIN.equals(request.type())) {
            login(request, session);
            return;
        }
        var host = session.authenticatedHost();
        if (host.isEmpty()) {
            session.send(error(responseType(request.type()), request.requestId(), request.roomCode(),
                    "UNAUTHORIZED", "Host login is required"));
            return;
        }
        if (PING.equals(request.type())) {
            session.send(new ProtocolMessage(PONG, request.requestId(), request.roomCode(), "OK", null, Map.of()));
            return;
        }
        if (!isHostCommand(request.type())) {
            session.send(error(responseType(request.type()), request.requestId(), request.roomCode(),
                    "BAD_REQUEST", "Unsupported TLS command"));
            return;
        }
        authenticatedCommands.handle(request, session, host.orElseThrow());
    }

    private void login(ProtocolMessage request, TlsSessionContext session) throws java.io.IOException {
        if (session.authenticatedHost().isPresent()) {
            session.send(error(HOST_LOGIN_RESULT, request.requestId(), null,
                    "BAD_REQUEST", "This TLS session is already authenticated"));
            return;
        }
        Object usernameValue = request.payload().get("username");
        Object passwordValue = request.payload().get("password");
        if (!(usernameValue instanceof String username) || username.isBlank()
                || username.length() > MAX_USERNAME_LENGTH
                || !(passwordValue instanceof String password) || password.isEmpty()
                || password.length() > MAX_PASSWORD_LENGTH) {
            session.send(error(HOST_LOGIN_RESULT, request.requestId(), null,
                    "BAD_REQUEST", "Username and password are required"));
            return;
        }
        if (!loginAttempts.allow(session, username)) {
            session.send(error(HOST_LOGIN_RESULT, request.requestId(), null,
                    "UNAUTHORIZED", "Too many failed login attempts; try again later"));
            return;
        }

        char[] passwordCharacters = password.toCharArray();
        try {
            var verified = authenticator.authenticate(username, passwordCharacters);
            if (verified.isEmpty() || !session.authenticate(verified.orElseThrow())) {
                loginAttempts.failed(session, username);
                session.send(error(HOST_LOGIN_RESULT, request.requestId(), null,
                        "UNAUTHORIZED", "Invalid host credentials"));
                return;
            }
            loginAttempts.succeeded(session, username);
            AuthenticatedHost host = verified.orElseThrow();
            session.send(new ProtocolMessage(HOST_LOGIN_RESULT, request.requestId(), null,
                    "OK", null, Map.of("hostId", Long.toString(host.id()), "username", host.username())));
        } catch (SQLException failure) {
            LOG.log(System.Logger.Level.ERROR, "Host authentication database lookup failed", failure);
            session.send(error(HOST_LOGIN_RESULT, request.requestId(), null,
                    "INTERNAL_ERROR", "Host authentication is temporarily unavailable"));
        } finally {
            Arrays.fill(passwordCharacters, '\0');
        }
    }

    private static boolean validRequestId(String requestId) {
        return requestId != null && !requestId.isBlank() && requestId.length() <= MAX_REQUEST_ID_LENGTH;
    }

    private static boolean isHostCommand(String type) {
        return switch (type) {
            case CREATE_ROOM, CLOSE_ROOM, START_POLL, CLOSE_POLL, CREATE_QUIZ, LIST_QUIZZES, LIST_QUIZ_QUESTIONS,
                    GET_QUIZ_QUESTION, UPDATE_QUIZ_QUESTION, START_QUIZ, NEXT_QUESTION,
                    OPEN_BUZZER, FINISH_QUIZ, SEND_QUESTION, GET_ROOM_ACTIVITY, SAVE_BANK_QUESTION,
                    LIST_BANK_QUESTIONS, GET_BANK_QUESTION, DELETE_BANK_QUESTION,
                    END_QUESTION, KICK_PLAYER, APPROVE_REJOIN, DENY_REJOIN, SEND_ANNOUNCEMENT -> true;
            default -> false;
        };
    }

    private static String responseType(String requestType) {
        return switch (requestType) {
            case PING -> PONG;
            case HOST_LOGIN -> HOST_LOGIN_RESULT;
            case CREATE_ROOM -> CREATE_ROOM_RESULT;
            case CLOSE_ROOM -> CLOSE_ROOM_RESULT;
            case START_POLL -> START_POLL_RESULT;
            case CLOSE_POLL -> CLOSE_POLL_RESULT;
            case CREATE_QUIZ -> CREATE_QUIZ_RESULT;
            case LIST_QUIZZES -> LIST_QUIZZES_RESULT;
            case LIST_QUIZ_QUESTIONS -> LIST_QUIZ_QUESTIONS_RESULT;
            case GET_QUIZ_QUESTION -> GET_QUIZ_QUESTION_RESULT;
            case UPDATE_QUIZ_QUESTION -> UPDATE_QUIZ_QUESTION_RESULT;
            case START_QUIZ -> START_QUIZ_RESULT;
            case NEXT_QUESTION -> NEXT_QUESTION_RESULT;
            case OPEN_BUZZER -> OPEN_BUZZER_RESULT;
            case FINISH_QUIZ -> FINISH_QUIZ_RESULT;
            case SEND_QUESTION -> SEND_QUESTION_RESULT;
            case GET_ROOM_ACTIVITY -> GET_ROOM_ACTIVITY_RESULT;
            case SAVE_BANK_QUESTION -> SAVE_BANK_QUESTION_RESULT;
            case LIST_BANK_QUESTIONS -> LIST_BANK_QUESTIONS_RESULT;
            case GET_BANK_QUESTION -> GET_BANK_QUESTION_RESULT;
            case DELETE_BANK_QUESTION -> DELETE_BANK_QUESTION_RESULT;
            case END_QUESTION -> END_QUESTION_RESULT;
            case KICK_PLAYER -> KICK_PLAYER_RESULT;
            case APPROVE_REJOIN -> APPROVE_REJOIN_RESULT;
            case DENY_REJOIN -> DENY_REJOIN_RESULT;
            case SEND_ANNOUNCEMENT -> SEND_ANNOUNCEMENT_RESULT;
            default -> requestType == null || requestType.isBlank() ? "ERROR" : requestType;
        };
    }

    private static ProtocolMessage error(String type, String requestId, String roomCode,
                                         String code, String message) {
        return new ProtocolMessage(type, requestId, roomCode, "ERROR", code, Map.of("message", message));
    }
}
