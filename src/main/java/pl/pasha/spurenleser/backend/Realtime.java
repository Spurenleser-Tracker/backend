package pl.pasha.spurenleser.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public final class Realtime extends TextWebSocketHandler {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth;
    private final Map<String, Client> clients = new ConcurrentHashMap<>();

    private static final class Client {
        private final WebSocketSession socket;
        private final long opened = System.currentTimeMillis();
        private final AtomicBoolean dirty = new AtomicBoolean();
        private volatile String token = "";
        private volatile String user = "";
        private long checked;

        private Client(WebSocketSession socket) {
            this.socket = new ConcurrentWebSocketSessionDecorator(socket, 5000, 8192);
        }
    }

    public Realtime(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public synchronized void afterConnectionEstablished(WebSocketSession session) throws IOException {
        if (clients.size() >= 128) {
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        session.setTextMessageSizeLimit(512);
        clients.put(session.getId(), new Client(session));
    }

    @Override
    protected synchronized void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        Client client = clients.get(session.getId());
        if (Objects.isNull(client)) {
            return;
        }
        try {
            var input = JSON.readTree(message.getPayload());
            if (!client.user.isEmpty() || !"authenticate".equals(input.path("type").asText())) {
                close(client, CloseStatus.POLICY_VIOLATION);
                return;
            }
            String token = input.path("token").asText();
            String user = auth.socketUser(token);
            if (clients.values().stream().filter(item -> user.equals(item.user)).count() >= 8) {
                close(client, CloseStatus.SERVICE_OVERLOAD);
                return;
            }
            client.token = token;
            client.checked = System.currentTimeMillis();
            client.user = user;
            send(client, "ready");
        } catch (ApiException exception) {
            close(client, new CloseStatus(4401, "authentication_required"));
        } catch (IOException | RuntimeException exception) {
            close(client, CloseStatus.BAD_DATA);
        }
    }

    void changed(String user) {
        if (!user.isEmpty()) {
            clients.values().stream().filter(client -> user.equals(client.user))
                    .forEach(client -> client.dirty.set(true));
        }
    }

    @Scheduled(fixedDelay = 250)
    synchronized void flush() {
        long now = System.currentTimeMillis();
        for (Client client : clients.values()) {
            try {
                if (client.user.isEmpty()) {
                    if (now - client.opened > 10000) {
                        close(client, CloseStatus.POLICY_VIOLATION);
                    }
                    continue;
                }
                boolean changed = client.dirty.getAndSet(false);
                if (changed || now - client.checked >= 20000) {
                    if (!client.user.equals(auth.socketUser(client.token))) {
                        close(client, new CloseStatus(4401, "authentication_required"));
                        continue;
                    }
                    client.checked = now;
                    send(client, changed ? "changed" : "heartbeat");
                }
            } catch (ApiException exception) {
                close(client, new CloseStatus(4401, "authentication_required"));
            } catch (IOException | RuntimeException exception) {
                close(client, CloseStatus.SERVER_ERROR);
            }
        }
    }

    private void send(Client client, String type) throws IOException {
        client.socket.sendMessage(new TextMessage(Api.json(Map.of("type", type))));
    }

    private void close(Client client, CloseStatus status) {
        clients.remove(client.socket.getId());
        try {
            client.socket.close(status);
        } catch (IOException ignored) {
            // The transport may already have disconnected.
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        Client client = clients.get(session.getId());
        if (Objects.nonNull(client)) {
            close(client, CloseStatus.SERVER_ERROR);
        }
    }
}
