package com.example.carrom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin Spring adapter: turns WebSocket frames into calls on {@link CarromRoom}.
 *
 * Client -> server (JSON):
 *   {"type":"join","room":"ABC","token":"<random id kept in the browser>"}
 *   {"type":"shoot","x":370,"dx":0.1,"dy":-1,"power":0.6}   (x = striker position on the baseline, board units)
 *   {"type":"resign"}
 *   {"type":"newgame"}
 */
@Component
public class CarromWebSocketHandler extends TextWebSocketHandler {

    private static final long ROOM_IDLE_MILLIS = 3L * 60 * 60 * 1000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, CarromRoom> rooms = new ConcurrentHashMap<>();

    /** Wraps a WebSocketSession; sending is synchronized because sessions are not thread-safe. */
    private static final class SessionClient implements CarromRoom.Client {
        private final WebSocketSession session;
        SessionClient(WebSocketSession session) { this.session = session; }

        @Override public boolean isOpen() { return session.isOpen(); }

        @Override public void send(String json) throws IOException {
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        }

        @Override public void close() {
            try { session.close(CloseStatus.NORMAL); } catch (IOException ignored) { }
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        JsonNode json = mapper.readTree(message.getPayload());
        String type = json.path("type").asText();
        SessionClient client = clientOf(session);

        if ("join".equals(type)) {
            String code = json.path("room").asText().trim().toUpperCase();
            String token = json.path("token").asText();
            if (code.isEmpty() || code.length() > 12 || token.isEmpty() || token.length() > 64) {
                client.send("{\"type\":\"error\",\"message\":\"Room code and token are required\"}");
                return;
            }
            CarromRoom room = rooms.computeIfAbsent(code, CarromRoom::new);
            if (room.join(token, client) == null) {
                client.send("{\"type\":\"error\",\"message\":\"Room is full\",\"fatal\":true}");
                return;
            }
            session.getAttributes().put("room", code);
            return;
        }

        Object code = session.getAttributes().get("room");
        CarromRoom room = code == null ? null : rooms.get((String) code);
        if (room == null) {
            client.send("{\"type\":\"error\",\"message\":\"Join a room first\"}");
            return;
        }

        switch (type) {
            case "shoot" -> room.shoot(client, json.path("x").asDouble(Double.NaN), json.path("dx").asDouble(Double.NaN),
                    json.path("dy").asDouble(Double.NaN), json.path("power").asDouble(Double.NaN));
            case "resign" -> room.resign(client);
            case "newgame" -> room.newGame(client);
            default -> client.send("{\"type\":\"error\",\"message\":\"Unknown message type\"}");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Object code = session.getAttributes().get("room");
        if (code == null) return;
        CarromRoom room = rooms.get((String) code);
        if (room != null) room.disconnect(clientOf(session));
    }

    /** One SessionClient per session, so identity comparisons inside CarromRoom work. */
    private SessionClient clientOf(WebSocketSession session) {
        return (SessionClient) session.getAttributes().computeIfAbsent("client", k -> new SessionClient(session));
    }

    /** Drop rooms nobody is connected to and nobody has touched for a few hours. */
    @Scheduled(fixedDelay = 10 * 60 * 1000)
    public void cleanUpIdleRooms() {
        long now = System.currentTimeMillis();
        rooms.entrySet().removeIf(e -> !e.getValue().hasConnectedClients()
                && now - e.getValue().getLastActive() > ROOM_IDLE_MILLIS);
    }
}
