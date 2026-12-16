package pl.pasha.spurenleser.backend;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
final class TrackerServer {
    private static final Logger LOG = LoggerFactory.getLogger(TrackerServer.class);
    private final Map<TrackerProtocol, List<ServerSocket>> listeners = new EnumMap<>(TrackerProtocol.class);
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final Environment environment;
    private final Store store;
    private final Realtime realtime;

    TrackerServer(Environment environment, Store store, Realtime realtime) {
        this.environment = environment;
        this.store = store;
        this.realtime = realtime;
    }

    String host() {
        return environment.getProperty("TRACKER_TCP_HOST", "").trim();
    }

    List<Integer> ports(TrackerProtocol protocol) {
        return listeners.getOrDefault(protocol, List.of()).stream()
                .filter(server -> !server.isClosed()).map(ServerSocket::getLocalPort).toList();
    }

    @PostConstruct
    void start() throws IOException {
        String address = environment.getProperty("TRACKER_TCP_BIND", "127.0.0.1");
        try {
            for (TrackerProtocol protocol : TrackerProtocol.values()) {
                int first = environment.getProperty("TRACKER_" + protocol.name() + "_PORT", Integer.class, 0);
                if (first == 0) {
                    continue;
                }
                int count = environment.getProperty("TRACKER_PORT_COUNT", Integer.class, 16);
                if (count < 2 || count > 256 || first < 1 || first > 65536 - count
                        || !host().matches("[A-Za-z0-9][A-Za-z0-9.-]{0,53}[A-Za-z0-9]")) {
                    throw new IllegalArgumentException("Invalid tracker TCP host or port range");
                }
                for (int port = first; port < first + count; port++) {
                    listen(protocol, new InetSocketAddress(address, port));
                }
            }
        } catch (IOException | RuntimeException exception) {
            stop();
            throw exception;
        }
    }

    @SuppressWarnings("PMD.CloseResource") // The listener is owned by this component until stop().
    int listen(TrackerProtocol protocol, InetSocketAddress address) throws IOException {
        ServerSocket server = new ServerSocket();
        listeners.computeIfAbsent(protocol, ignored -> new ArrayList<>()).add(server);
        server.bind(address);
        Thread.ofVirtual().name(protocol.id() + "-listener").start(() -> accept(protocol, server));
        return server.getLocalPort();
    }

    @SuppressWarnings("PMD.CloseResource") // The connection thread owns each accepted socket.
    private void accept(TrackerProtocol protocol, ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                clients.add(socket);
                if (clients.size() > 256 || server.isClosed()) {
                    clients.remove(socket);
                    socket.close();
                    continue;
                }
                Thread.startVirtualThread(() -> handle(protocol, socket));
            } catch (IOException exception) {
                if (!server.isClosed()) {
                    LOG.warn("Cannot accept {} connection", protocol);
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000_000L);
                }
            }
        }
    }

    private void handle(TrackerProtocol protocol, Socket socket) {
        try (socket;
                DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                DataOutputStream output = new DataOutputStream(socket.getOutputStream())) {
            socket.setSoTimeout(15000);
            protocol.decoder.serve(input, output, new Connection(protocol, socket));
        } catch (IOException | ApiException exception) {
            LOG.debug("{} connection closed without further acknowledgement", protocol);
        } catch (RuntimeException exception) {
            LOG.warn("{} processing failed ({})", protocol, exception.getClass().getSimpleName());
        } finally {
            clients.remove(socket);
        }
    }

    @PreDestroy
    void stop() {
        listeners.values().forEach(group -> group.forEach(TrackerServer::close));
        listeners.clear();
        clients.forEach(TrackerServer::close);
    }

    private static void close(java.io.Closeable resource) {
        try {
            resource.close();
        } catch (IOException exception) {
            LOG.debug("Tracker socket close failed");
        }
    }

    private final class Connection implements TrackerSession {
        private final TrackerProtocol protocol;
        private final Socket socket;
        private Document device;

        Connection(TrackerProtocol protocol, Socket socket) {
            this.protocol = protocol;
            this.socket = socket;
        }

        @Override
        public boolean login(String imei) throws IOException {
            String key = protocol.key(imei, socket.getLocalPort());
            if (Objects.nonNull(device)) {
                return key.equals(device.getString("external_key"));
            }
            device = store.collection("devices").find(new Document("external_key", key)
                    .append("protocol", protocol.id()).append("owner_id", new Document("$gt", ""))
                    .append("deleting", new Document("$ne", true))).first();
            if (Objects.isNull(device)) {
                return false;
            }
            socket.setSoTimeout(300000);
            return true;
        }

        @Override
        public void heartbeat() throws IOException {
            Document current = store.collection("devices").findOneAndUpdate(
                    new Document("_id", device.get("_id")).append("external_key", device.getString("external_key"))
                            .append("owner_id", device.getString("owner_id")).append("deleting", new Document("$ne", true)),
                    new Document("$max", new Document("last_seen_at", new java.util.Date())));
            if (Objects.isNull(current)) {
                throw new IOException("Tracker no longer available");
            }
            notifyUsers(current);
        }

        @Override
        public void save(List<TrackerFix> fixes) throws IOException {
            if (Objects.isNull(device) || fixes.isEmpty()) {
                throw new IOException("Missing tracker or records");
            }
            Instant now = Instant.now();
            Map<String, Document> events = new LinkedHashMap<>();
            for (TrackerFix fix : fixes) {
                Document event = fix.event(device.getString("_id"), protocol.id(), now);
                events.put(event.getString("_id"), event);
                if (fix.extra().containsKey("battery_mv") || fix.extra().containsKey("battery_percent")) {
                    Document battery = fix.battery(device.getString("_id"), protocol.id(), now);
                    events.put(battery.getString("_id"), battery);
                }
            }
            notifyUsers(TelemetryService.save(store, device, events.values()));
        }

        private void notifyUsers(Document current) {
            realtime.changed(current.getString("owner_id"));
            current.getList("shares", Document.class, List.of()).stream()
                    .map(share -> share.getString("user")).filter(Objects::nonNull).forEach(realtime::changed);
        }
    }
}
