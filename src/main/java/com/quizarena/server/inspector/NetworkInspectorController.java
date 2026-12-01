package com.quizarena.server.inspector;

import com.quizarena.metrics.NetworkEvent;
import com.quizarena.metrics.NetworkEventBus;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.css.PseudoClass;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.layout.HBox;
import javafx.util.Duration;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static com.quizarena.metrics.NetworkEvent.Kind.*;

/**
 * Member 4: host-only, read-only view of the real {@link NetworkEventBus}. It shows the bounded
 * ring of recent events and the bus's own running counters, refreshed once per second.
 * Nothing here is simulated.
 */
public final class NetworkInspectorController {

    private static final PseudoClass ACTIVE = PseudoClass.getPseudoClass("active");
    private static final PseudoClass PAUSED = PseudoClass.getPseudoClass("paused");
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private enum Filter { ALL, TCP, UDP, TLS, ALERTS }

    @FXML private Label liveBadge;
    @FXML private Label activeConnPill;
    @FXML private Button pauseButton;
    @FXML private Label tcpStats;
    @FXML private Label tlsStats;
    @FXML private Label udpStats;
    @FXML private Label alertStats;
    @FXML private Button filterAll;
    @FXML private Button filterTcp;
    @FXML private Button filterUdp;
    @FXML private Button filterTls;
    @FXML private Button filterAlerts;
    @FXML private CheckBox hideHeartbeats;
    @FXML private TableView<NetworkEvent> eventTable;
    @FXML private TableColumn<NetworkEvent, String> timeColumn;
    @FXML private TableColumn<NetworkEvent, NetworkEvent.Kind> kindColumn;
    @FXML private TableColumn<NetworkEvent, String> connectionColumn;
    @FXML private TableColumn<NetworkEvent, String> remoteColumn;
    @FXML private TableColumn<NetworkEvent, Long> bytesColumn;
    @FXML private TableColumn<NetworkEvent, String> detailColumn;

    private NetworkEventBus bus;
    private Timeline refresher;
    private Filter activeFilter = Filter.ALL;
    private boolean paused;
    private long lastTotalEvents = -1;
    private Filter lastRenderedFilter;
    private boolean lastRenderedHideHeartbeats;

    @FXML
    private void initialize() {
        timeColumn.setCellValueFactory(row -> new ReadOnlyStringWrapper(TIME.format(row.getValue().timestamp())));
        kindColumn.setCellValueFactory(row -> new ReadOnlyObjectWrapper<>(row.getValue().kind()));
        connectionColumn.setCellValueFactory(row -> new ReadOnlyStringWrapper(
                row.getValue().connectionId() == null || row.getValue().connectionId().isBlank()
                        ? "—" : row.getValue().connectionId()));
        remoteColumn.setCellValueFactory(row -> new ReadOnlyStringWrapper(
                row.getValue().remote() == null || row.getValue().remote().isBlank()
                        ? "—" : row.getValue().remote()));
        bytesColumn.setCellValueFactory(row -> new ReadOnlyObjectWrapper<>(row.getValue().bytes()));
        detailColumn.setCellValueFactory(row -> new ReadOnlyStringWrapper(readableDetail(row.getValue())));

        kindColumn.setCellFactory(column -> new TableCell<>() {
            @Override protected void updateItem(NetworkEvent.Kind kind, boolean empty) {
                super.updateItem(kind, empty);
                if (empty || kind == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                var badge = new Label(kind.name());
                badge.getStyleClass().addAll("kind-badge", badgeClass(kind));
                var box = new HBox(badge);
                box.setAlignment(Pos.CENTER_LEFT);
                setText(null);
                setGraphic(box);
            }
        });

        bytesColumn.setCellFactory(column -> new TableCell<>() {
            @Override protected void updateItem(Long value, boolean empty) {
                super.updateItem(value, empty);
                if (empty || value == null) {
                    setText(null);
                } else {
                    setText(value <= 0 ? "—" : bytes(value));
                }
            }
        });

        eventTable.setPlaceholder(new Label("No network events yet."));
        updateFilterButtons();
    }

    /** Connects the read-only inspector view to the live bus. Must be called on the JavaFX thread. */
    void bind(NetworkEventBus bus) {
        this.bus = Objects.requireNonNull(bus, "bus");
        refresh();
        refresher = new Timeline(new KeyFrame(Duration.seconds(1), tick -> refresh()));
        refresher.setCycleCount(Animation.INDEFINITE);
        refresher.play();
    }

    @FXML private void showAll() { setFilter(Filter.ALL); }
    @FXML private void showTcp() { setFilter(Filter.TCP); }
    @FXML private void showUdp() { setFilter(Filter.UDP); }
    @FXML private void showTls() { setFilter(Filter.TLS); }
    @FXML private void showAlerts() { setFilter(Filter.ALERTS); }

    @FXML private void toggleHeartbeats() {
        refreshTable(true);
    }

    @FXML private void togglePause() {
        paused = !paused;
        pauseButton.setText(paused ? "Resume" : "Pause");
        liveBadge.setText(paused ? "HOST ONLY · PAUSED" : "HOST ONLY · LIVE");
        liveBadge.pseudoClassStateChanged(PAUSED, paused);
        if (!paused) {
            refreshTable(true);
        }
    }

    private void setFilter(Filter filter) {
        if (activeFilter == filter) return;
        activeFilter = filter;
        updateFilterButtons();
        refreshTable(true);
    }

    private void updateFilterButtons() {
        filterAll.pseudoClassStateChanged(ACTIVE, activeFilter == Filter.ALL);
        filterTcp.pseudoClassStateChanged(ACTIVE, activeFilter == Filter.TCP);
        filterUdp.pseudoClassStateChanged(ACTIVE, activeFilter == Filter.UDP);
        filterTls.pseudoClassStateChanged(ACTIVE, activeFilter == Filter.TLS);
        filterAlerts.pseudoClassStateChanged(ACTIVE, activeFilter == Filter.ALERTS);
    }

    /** Reloads the newest-first event list and the counters from the bus. */
    void refresh() {
        long accepted = bus.count(ACCEPT);
        long disconnected = bus.count(DISCONNECT);
        long activeTcp = Math.max(0L, accepted - disconnected);
        long tlsConnected = bus.count(TLS_CONNECTED);
        long tlsDisconnected = bus.count(TLS_DISCONNECTED);
        long activeTls = Math.max(0L, tlsConnected - tlsDisconnected);

        activeConnPill.setText("Active TCP: " + activeTcp + (activeTls > 0 ? " · TLS: " + activeTls : ""));
        tcpStats.setText(String.format(Locale.ROOT,
                "TCP  active %d · accepted %d · disconnected %d · read %s · written %s · rejected frames %d",
                activeTcp, accepted, disconnected, bytes(bus.totalBytes(READ)),
                bytes(bus.totalBytes(WRITE)), bus.count(FRAME_REJECTED)));
        tlsStats.setText(String.format(Locale.ROOT,
                "TLS 1.3  active %d · handshakes %d · commands %d · closed %d",
                activeTls, tlsConnected, bus.count(TLS_COMMAND), tlsDisconnected));
        udpStats.setText(String.format(Locale.ROOT,
                "UDP  received %d (%s) · sent %d (%s) · rejected %d",
                bus.count(UDP_RECEIVED), bytes(bus.totalBytes(UDP_RECEIVED)),
                bus.count(UDP_SENT), bytes(bus.totalBytes(UDP_SENT)), bus.count(UDP_REJECTED)));

        refreshTable(false);
    }

    private void refreshTable(boolean force) {
        List<NetworkEvent> recent = bus.recent();
        long totalEvents = totalEventCount();
        boolean hideHb = hideHeartbeats.isSelected();
        if (!paused && (force || totalEvents != lastTotalEvents
                || activeFilter != lastRenderedFilter || hideHb != lastRenderedHideHeartbeats)) {
            NetworkEvent selected = eventTable.getSelectionModel().getSelectedItem();
            List<NetworkEvent> filtered = new ArrayList<>(recent.size());
            for (int i = recent.size() - 1; i >= 0; i--) {
                NetworkEvent event = recent.get(i);
                if (matches(event, activeFilter, hideHb)) {
                    filtered.add(event);
                }
            }
            eventTable.getItems().setAll(filtered);
            if (selected != null) {
                int idx = filtered.indexOf(selected);
                if (idx >= 0) {
                    eventTable.getSelectionModel().select(idx);
                }
            }
            lastTotalEvents = totalEvents;
            lastRenderedFilter = activeFilter;
            lastRenderedHideHeartbeats = hideHb;
        }
        alertStats.setText(String.format(Locale.ROOT,
                "Alerts  Presence warnings %d · errors %d · showing %d / %d events",
                bus.count(PRESENCE_WARNING), bus.count(ERROR), eventTable.getItems().size(), recent.size()));
    }

    private long totalEventCount() {
        long sum = 0;
        for (var kind : NetworkEvent.Kind.values()) {
            sum += bus.count(kind);
        }
        return sum;
    }

    private static boolean matches(NetworkEvent event, Filter filter, boolean hideHeartbeats) {
        if (hideHeartbeats && event.kind() == UDP_RECEIVED
                && event.detail() != null && event.detail().startsWith("HEARTBEAT")) {
            return false;
        }
        return switch (filter) {
            case ALL -> true;
            case TCP -> event.kind() == ACCEPT || event.kind() == READ || event.kind() == WRITE
                    || event.kind() == DISCONNECT || event.kind() == FRAME_REJECTED
                    || event.kind() == SERVER_STARTED || event.kind() == SERVER_STOPPED;
            case UDP -> event.kind() == UDP_RECEIVED || event.kind() == UDP_SENT
                    || event.kind() == UDP_REJECTED || event.kind() == PRESENCE_WARNING;
            case TLS -> event.kind() == TLS_CONNECTED || event.kind() == TLS_COMMAND
                    || event.kind() == TLS_DISCONNECTED
                    || (event.kind() == SERVER_STARTED && event.remote() != null && event.remote().startsWith("tls:"));
            case ALERTS -> event.kind() == ERROR || event.kind() == PRESENCE_WARNING
                    || event.kind() == FRAME_REJECTED || event.kind() == UDP_REJECTED;
        };
    }

    private static String readableDetail(NetworkEvent event) {
        if (event.detail() != null && !event.detail().isBlank()) {
            return event.detail();
        }
        return switch (event.kind()) {
            case READ -> "TCP socket read";
            case WRITE -> "TCP socket write";
            default -> "";
        };
    }

    private static String badgeClass(NetworkEvent.Kind kind) {
        return switch (kind) {
            case ACCEPT, SERVER_STARTED, TLS_CONNECTED -> "badge-ok";
            case READ, WRITE -> "badge-io";
            case UDP_RECEIVED, UDP_SENT -> "badge-udp";
            case TLS_COMMAND -> "badge-tls";
            case PRESENCE_WARNING -> "badge-warn";
            case ERROR, FRAME_REJECTED, UDP_REJECTED -> "badge-err";
            case DISCONNECT, SERVER_STOPPED, TLS_DISCONNECTED -> "badge-muted";
        };
    }

    /** Stops the refresh timer when the window closes. */
    void stop() {
        if (refresher != null) {
            refresher.stop();
        }
    }

    static String bytes(long count) {
        if (count < 1024) {
            return count + " B";
        }
        if (count < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", count / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", count / (1024.0 * 1024));
    }
}
