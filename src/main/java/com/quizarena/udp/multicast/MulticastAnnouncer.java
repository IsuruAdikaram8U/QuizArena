package com.quizarena.udp.multicast;

import com.quizarena.metrics.NetworkEvent;
import com.quizarena.metrics.NetworkEventBus;
import com.quizarena.udp.DatagramCodec;
import com.quizarena.udp.UdpMessage;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.StandardSocketOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Server-side multicast sender for supplementary {@code ANNOUNCEMENT} hints.
 *
 * Datagrams use TTL 1 so they stay on the local network. {@link #announce} only queues the
 * message for one background sender thread, so it is safe to call while holding game locks.
 * Announcements never carry answers, options or scores; those stay on reliable TCP.
 */
public final class MulticastAnnouncer implements AutoCloseable {

    /** Longest announcement text sent; longer text is shortened. */
    public static final int MAX_MESSAGE_CHARS = 200;

    private final List<MulticastSocket> sockets;
    private final InetAddress group;
    private final int port;
    private final NetworkEventBus events;
    private final ExecutorService sender;

    private MulticastAnnouncer(List<MulticastSocket> sockets, InetAddress group, int port, NetworkEventBus events) {
        this.sockets = List.copyOf(sockets);
        this.group = group;
        this.port = port;
        this.events = events;
        this.sender = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "quiz-udp-multicast");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Opens a sending socket for {@code group:port} on {@code nif}. Multicast loopback is
     * enabled so player windows on the server's own computer also receive the announcements.
     */
    public static MulticastAnnouncer open(InetAddress group, int port, NetworkInterface nif, NetworkEventBus events)
            throws IOException {
        Objects.requireNonNull(nif, "nif");
        return open(group, port, List.of(nif), events);
    }

    /**
     * Opens sending sockets for {@code group:port} across each usable interface in {@code interfaces}.
     * Interfaces that cannot bind are skipped; fails only if none can open.
     */
    public static MulticastAnnouncer open(InetAddress group, int port, List<NetworkInterface> interfaces,
                                          NetworkEventBus events) throws IOException {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(interfaces, "interfaces");
        Objects.requireNonNull(events, "events");
        if (!group.isMulticastAddress()) {
            throw new IllegalArgumentException(group + " is not a multicast address");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        if (interfaces.isEmpty()) {
            throw new IOException("No network interface available for multicast");
        }
        List<MulticastSocket> opened = new ArrayList<>();
        IOException lastFailure = null;
        for (NetworkInterface nif : interfaces) {
            if (nif == null) continue;
            MulticastSocket socket = new MulticastSocket();
            try {
                socket.setTimeToLive(1);
                socket.setNetworkInterface(nif);
                socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
                opened.add(socket);
            } catch (IOException failure) {
                lastFailure = failure;
                socket.close();
            }
        }
        if (opened.isEmpty()) {
            throw lastFailure != null ? lastFailure : new IOException("No network interface available for multicast");
        }
        return new MulticastAnnouncer(opened, group, port, events);
    }

    /** Queues one announcement for a room. Returns immediately; delivery is best effort. */
    public void announce(String roomCode, String message) {
        if (roomCode == null || roomCode.isBlank() || message == null || message.isBlank()) {
            return;
        }
        String text = message.strip();
        if (text.length() > MAX_MESSAGE_CHARS) {
            text = text.substring(0, MAX_MESSAGE_CHARS - 1) + "…";
        }
        UdpMessage announcement = UdpMessage.announcement(roomCode.strip(), text);
        try {
            sender.execute(() -> send(announcement));
        } catch (RejectedExecutionException closed) {
            // Announcer already closed; announcements are optional.
        }
    }

    private void send(UdpMessage announcement) {
        String target = group.getHostAddress() + ":" + port;
        byte[] body;
        try {
            body = DatagramCodec.encode(announcement);
        } catch (IllegalArgumentException failure) {
            events.publish(NetworkEvent.Kind.ERROR, null, target, 0, "multicast announcement not sent: " + failure);
            return;
        }
        int delivered = 0;
        IOException lastFailure = null;
        for (MulticastSocket socket : sockets) {
            if (socket.isClosed()) continue;
            try {
                socket.send(new DatagramPacket(body, body.length, group, port));
                delivered++;
            } catch (IOException failure) {
                if (!socket.isClosed()) {
                    lastFailure = failure;
                }
            }
        }
        if (delivered > 0) {
            events.publish(NetworkEvent.Kind.UDP_SENT, null, target, body.length,
                    "ANNOUNCEMENT multicast room=" + announcement.roomCode() + " \"" + announcement.message() + "\"");
        } else if (lastFailure != null) {
            events.publish(NetworkEvent.Kind.ERROR, null, target, 0, "multicast announcement not sent: " + lastFailure);
        }
    }

    @Override
    public void close() {
        sender.shutdown();
        for (MulticastSocket socket : sockets) {
            socket.close();
        }
    }
}
