package com.quizarena.udp.multicast;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Chooses network interfaces for multicast announcements.
 *
 * Group membership is per interface: a listener only receives datagrams that arrive on an
 * interface it joined. The sender therefore prefers physical LAN interfaces (and can send
 * across all usable non-virtual LAN interfaces), while listeners join every usable interface,
 * so delivery does not depend on both sides guessing the same adapter (VPN, WSL, Hyper-V and
 * VirtualBox adapters make single-adapter guessing unreliable on Windows).
 */
public final class MulticastInterfaces {

    /** Any routable address works; connecting a UDP socket sends nothing, it only picks a route. */
    private static final String ROUTE_PROBE = "8.8.8.8";

    private MulticastInterfaces() {
    }

    /**
     * The preferred single interface to send announcements on: the configured one, otherwise
     * the preferred physical/LAN interface from {@link #forSendingAll(String)}, or null if none.
     */
    public static NetworkInterface forSending(String configuredName) throws SocketException {
        List<NetworkInterface> all = forSendingAll(configuredName);
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * All interfaces the announcer should send on: only the configured one if specified, otherwise
     * every usable non-virtual, non-loopback LAN interface (with the default-route interface first
     * when it is physical), falling back to virtual non-loopback or loopback if nothing else exists.
     */
    public static List<NetworkInterface> forSendingAll(String configuredName) throws SocketException {
        if (isConfigured(configuredName)) {
            return List.of(named(configuredName));
        }
        Map<String, NetworkInterface> physical = new LinkedHashMap<>();
        NetworkInterface routed = defaultRouteInterface();
        if (routed != null && usable(routed) && !isLoopback(routed) && !isPointToPoint(routed) && !isVirtual(routed)) {
            physical.put(routed.getName(), routed);
        }
        List<NetworkInterface> candidates = forReceiving(null);
        for (NetworkInterface nif : candidates) {
            if (!isLoopback(nif) && !isPointToPoint(nif) && !isVirtual(nif)) {
                physical.putIfAbsent(nif.getName(), nif);
            }
        }
        if (!physical.isEmpty()) {
            return List.copyOf(physical.values());
        }
        List<NetworkInterface> nonLoopback = candidates.stream().filter(nif -> !isLoopback(nif)).toList();
        if (!nonLoopback.isEmpty()) {
            return nonLoopback;
        }
        return candidates.isEmpty() ? List.of() : List.of(candidates.get(0));
    }

    /**
     * The interfaces a listener joins: only the configured one, otherwise every active,
     * multicast-capable interface with an IPv4 address (including loopback).
     */
    public static List<NetworkInterface> forReceiving(String configuredName) throws SocketException {
        if (isConfigured(configuredName)) {
            return List.of(named(configuredName));
        }
        List<NetworkInterface> usable = new ArrayList<>();
        for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (usable(nif)) {
                usable.add(nif);
            }
        }
        return List.copyOf(usable);
    }

    private static NetworkInterface defaultRouteInterface() {
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(InetAddress.getByName(ROUTE_PROBE), 9);
            InetAddress local = probe.getLocalAddress();
            return local == null || local.isAnyLocalAddress() ? null : NetworkInterface.getByInetAddress(local);
        } catch (IOException | RuntimeException noRoute) {
            return null; // offline or no default gateway: fall back to the interface list
        }
    }

    private static boolean usable(NetworkInterface nif) {
        try {
            return nif.isUp() && nif.supportsMulticast()
                    && Collections.list(nif.getInetAddresses()).stream().anyMatch(Inet4Address.class::isInstance);
        } catch (SocketException failure) {
            return false;
        }
    }

    private static boolean isLoopback(NetworkInterface nif) {
        try {
            return nif.isLoopback();
        } catch (SocketException failure) {
            return false;
        }
    }

    private static boolean isPointToPoint(NetworkInterface nif) {
        try {
            return nif.isPointToPoint();
        } catch (SocketException failure) {
            return false;
        }
    }

    private static boolean isVirtual(NetworkInterface nif) {
        if (nif.isVirtual()) {
            return true;
        }
        String label = ((nif.getName() == null ? "" : nif.getName()) + " "
                + (nif.getDisplayName() == null ? "" : nif.getDisplayName())).toLowerCase(Locale.ROOT);
        return label.contains("wsl")
                || label.contains("hyper-v")
                || label.contains("vethernet")
                || label.contains("virtualbox")
                || label.contains("vbox")
                || label.contains("vmware")
                || label.contains("vmnet")
                || label.contains("wintun")
                || label.contains("wireguard")
                || label.contains("tailscale")
                || label.contains("zerotier")
                || label.contains("tap-windows")
                || label.contains("openvpn")
                || label.contains("vpn")
                || label.contains("docker")
                || label.contains("npcap")
                || label.contains("bluetooth");
    }

    private static boolean isConfigured(String configuredName) {
        return configuredName != null && !configuredName.isBlank();
    }

    private static NetworkInterface named(String configuredName) throws SocketException {
        NetworkInterface named = NetworkInterface.getByName(configuredName.strip());
        if (named == null) {
            throw new SocketException("No network interface named " + configuredName);
        }
        return named;
    }
}
