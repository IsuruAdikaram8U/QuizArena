package com.quizarena.server.inspector;

import com.quizarena.metrics.NetworkEvent;
import com.quizarena.metrics.NetworkEventBus;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Opt in on a desktop: mvn -Dquizarena.uiTests=true test. No windows are opened. */
@EnabledIfSystemProperty(named = "quizarena.uiTests", matches = "true")
class NetworkInspectorTest {

    @BeforeAll
    static void startToolkit() throws Exception {
        var ready = new CountDownLatch(1);
        try {
            Platform.startup(() -> { Platform.setImplicitExit(false); ready.countDown(); });
        } catch (IllegalStateException alreadyStarted) {
            ready.countDown();
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
    }

    @Test
    void showsRealBusEventsNewestFirstWithCounters() throws Exception {
        NetworkEventBus bus = new NetworkEventBus();
        bus.publish(NetworkEvent.Kind.ACCEPT, "c1", "/127.0.0.1:5555", 0, "client connected");
        bus.publish(NetworkEvent.Kind.READ, "c1", "/127.0.0.1:5555", 87, null);
        bus.publish(NetworkEvent.Kind.UDP_RECEIVED, null, "192.168.1.20:6000", 31, "DISCOVER");
        bus.publish(NetworkEvent.Kind.PRESENCE_WARNING, "p-1", "192.168.1.20:6001", 0, "no heartbeat");

        onFx(() -> {
            Loaded view = load(bus);
            @SuppressWarnings("unchecked")
            TableView<NetworkEvent> table = (TableView<NetworkEvent>) view.root.lookup("#eventTable");
            assertEquals(4, table.getItems().size());
            assertEquals(NetworkEvent.Kind.PRESENCE_WARNING, table.getItems().get(0).kind());
            assertTrue(text(view, "#tcpStats").contains("accepted 1"));
            assertTrue(text(view, "#tcpStats").contains("read 87 B"));
            assertTrue(text(view, "#udpStats").contains("received 1 (31 B)"));
            assertTrue(text(view, "#alertStats").contains("Presence warnings 1"));
            assertNull(view.root.lookup("#announceButton"), "announcements belong in Host Console, not Inspector");

            bus.publish(NetworkEvent.Kind.UDP_SENT, null, "239.10.10.10:5003", 90, "ANNOUNCEMENT");
            view.controller.refresh();
            assertEquals(5, table.getItems().size());
            view.controller.stop();
        });
    }

    @Test
    void filtersByCategoryHidesHeartbeatsAndPauses() throws Exception {
        NetworkEventBus bus = new NetworkEventBus();
        bus.publish(NetworkEvent.Kind.ACCEPT, "c1", "/127.0.0.1:5000", 0, "client connected");
        bus.publish(NetworkEvent.Kind.UDP_RECEIVED, "p1", "127.0.0.1:5002", 40, "HEARTBEAT room=LIVE01");
        bus.publish(NetworkEvent.Kind.TLS_CONNECTED, "tls-1", "/127.0.0.1:8443", 0, "TLSv1.3 · TLS_AES_256_GCM_SHA384");
        bus.publish(NetworkEvent.Kind.TLS_COMMAND, "tls-1", "/127.0.0.1:8443", 64, "CREATE_ROOM room=LIVE01");
        bus.publish(NetworkEvent.Kind.ERROR, null, null, 0, "sample error");

        onFx(() -> {
            Loaded view = load(bus);
            @SuppressWarnings("unchecked")
            TableView<NetworkEvent> table = (TableView<NetworkEvent>) view.root.lookup("#eventTable");
            CheckBox hideHb = (CheckBox) view.root.lookup("#hideHeartbeats");
            assertEquals(5, table.getItems().size());
            assertTrue(text(view, "#tlsStats").contains("handshakes 1"));
            assertTrue(text(view, "#tlsStats").contains("commands 1"));

            // Hide UDP heartbeats
            hideHb.setSelected(true);
            hideHb.getOnAction().handle(null);
            assertEquals(4, table.getItems().size());

            // Filter by TLS 1.3
            ((Button) view.root.lookup("#filterTls")).fire();
            assertEquals(2, table.getItems().size());

            // Filter by Warnings & Errors
            ((Button) view.root.lookup("#filterAlerts")).fire();
            assertEquals(1, table.getItems().size());
            assertEquals(NetworkEvent.Kind.ERROR, table.getItems().get(0).kind());

            // Pause freezes table updates while Resume catches up
            ((Button) view.root.lookup("#filterAll")).fire();
            ((Button) view.root.lookup("#pauseButton")).fire();
            bus.publish(NetworkEvent.Kind.ACCEPT, "c2", "/127.0.0.1:5001", 0, "client connected");
            view.controller.refresh();
            assertEquals(4, table.getItems().size());
            ((Button) view.root.lookup("#pauseButton")).fire();
            assertEquals(5, table.getItems().size());
            view.controller.stop();
        });
    }

    @Test
    void formatsByteCounts() {
        assertEquals("512 B", NetworkInspectorController.bytes(512));
        assertEquals("2.0 KB", NetworkInspectorController.bytes(2048));
        assertEquals("3.0 MB", NetworkInspectorController.bytes(3L * 1024 * 1024));
    }

    private record Loaded(Parent root, NetworkInspectorController controller) {
    }

    private static Loaded load(NetworkEventBus bus) {
        try {
            var loader = new FXMLLoader(NetworkInspectorTest.class.getResource("/fxml/inspector/NetworkInspector.fxml"));
            Parent root = loader.load();
            new Scene(root);
            root.applyCss();
            NetworkInspectorController controller = loader.getController();
            controller.bind(bus);
            return new Loaded(root, controller);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static String text(Loaded view, String id) {
        return ((Label) view.root.lookup(id)).getText();
    }

    private static void onFx(Runnable action) throws Exception {
        var done = new CompletableFuture<Void>();
        Platform.runLater(() -> {
            try {
                action.run();
                done.complete(null);
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        });
        done.get(10, TimeUnit.SECONDS);
    }
}
