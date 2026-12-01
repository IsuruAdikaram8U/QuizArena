package com.quizarena.security.tls;

import com.quizarena.metrics.NetworkEvent;
import com.quizarena.metrics.NetworkEventBus;
import com.quizarena.protocol.MessageCodec;
import com.quizarena.protocol.MessageTypes;
import com.quizarena.protocol.ProtocolMessage;
import com.quizarena.security.AuthenticatedHost;

import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** One authenticated-encryption transport session; authorization is added by the command layer. */
public final class TlsHostSession implements TlsSessionContext, AutoCloseable {
    private static final long MAX_PRE_AUTH_TIMEOUT_MS = 15_000L;
    private static final int MAX_PRE_AUTH_FRAMES = 10;

    private final String sessionId = "tls-" + UUID.randomUUID().toString().substring(0, 6);
    private final SSLSocket socket;
    private final TlsRequestHandler handler;
    private final int fullSocketTimeoutMs;
    private final NetworkEventBus events;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<AuthenticatedHost> authenticatedHost = new AtomicReference<>();
    private BufferedOutputStream output;

    TlsHostSession(SSLSocket socket, TlsRequestHandler handler) {
        this(socket, handler, Duration.ofSeconds(60), null);
    }

    TlsHostSession(SSLSocket socket, TlsRequestHandler handler, Duration socketTimeout) {
        this(socket, handler, socketTimeout, null);
    }

    TlsHostSession(SSLSocket socket, TlsRequestHandler handler, Duration socketTimeout, NetworkEventBus events) {
        this.socket = Objects.requireNonNull(socket, "socket");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.fullSocketTimeoutMs = Math.toIntExact(Objects.requireNonNull(socketTimeout, "socketTimeout").toMillis());
        this.events = events;
    }

    void run() throws Exception {
        String remote = String.valueOf(socket.getRemoteSocketAddress());
        int preAuthTimeoutMs = (int) Math.min(fullSocketTimeoutMs, MAX_PRE_AUTH_TIMEOUT_MS);
        long preAuthDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(preAuthTimeoutMs);
        socket.setSoTimeout(preAuthTimeoutMs);
        boolean handshaked = false;
        String closeReason = "session closed";
        try {
            socket.startHandshake();
            handshaked = true;
            if (events != null) {
                var ssl = socket.getSession();
                events.publish(NetworkEvent.Kind.TLS_CONNECTED, sessionId, remote, 0,
                        ssl.getProtocol() + " · " + ssl.getCipherSuite());
            }
            output = new BufferedOutputStream(socket.getOutputStream());
            var frames = new TlsFrameReader(new BufferedInputStream(socket.getInputStream()));
            int preAuthFrames = 0;
            boolean restoredTimeout = false;
            byte[] frame;
            while (!closed.get()) {
                if (authenticatedHost.get() == null) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(preAuthDeadlineNanos - System.nanoTime());
                    if (remainingMs <= 0 || preAuthFrames >= MAX_PRE_AUTH_FRAMES) {
                        throw new IOException("TLS session did not authenticate within the allowed window");
                    }
                    socket.setSoTimeout((int) Math.max(1L, Math.min(preAuthTimeoutMs, remainingMs)));
                } else if (!restoredTimeout) {
                    socket.setSoTimeout(fullSocketTimeoutMs);
                    restoredTimeout = true;
                }
                frame = frames.nextFrame();
                if (frame == null) break;
                if (authenticatedHost.get() == null) {
                    preAuthFrames++;
                }
                ProtocolMessage decoded = MessageCodec.decodeJson(frame);
                if (events != null && !MessageTypes.PING.equals(decoded.type())
                        && !MessageTypes.GET_ROOM_ACTIVITY.equals(decoded.type())) {
                    String detail = decoded.roomCode() != null && !decoded.roomCode().isBlank()
                            ? decoded.type() + " room=" + decoded.roomCode()
                            : decoded.type();
                    events.publish(NetworkEvent.Kind.TLS_COMMAND, sessionId, remote, frame.length, detail);
                }
                handler.handle(decoded, this);
                if (authenticatedHost.get() != null && !restoredTimeout) {
                    socket.setSoTimeout(fullSocketTimeoutMs);
                    restoredTimeout = true;
                }
            }
        } catch (Exception failure) {
            closeReason = failure.getMessage() == null || failure.getMessage().isBlank()
                    ? failure.getClass().getSimpleName() : failure.getMessage();
            throw failure;
        } finally {
            if (events != null && handshaked) {
                events.publish(NetworkEvent.Kind.TLS_DISCONNECTED, sessionId, remote, 0, closeReason);
            }
        }
    }

    @Override public synchronized void send(ProtocolMessage message) throws IOException {
        if (closed.get() || output == null) throw new IOException("TLS session is closed");
        output.write(MessageCodec.encodeLine(message));
        output.flush();
    }

    @Override public Optional<AuthenticatedHost> authenticatedHost() {
        return Optional.ofNullable(authenticatedHost.get());
    }

    @Override public boolean authenticate(AuthenticatedHost host) {
        return authenticatedHost.compareAndSet(null, Objects.requireNonNull(host, "host"));
    }

    @Override public SocketAddress remoteAddress() {
        return socket.getRemoteSocketAddress();
    }

    @Override public String protocol() {
        return socket.getSession().getProtocol();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { socket.close(); } catch (IOException ignored) { }
    }
}
