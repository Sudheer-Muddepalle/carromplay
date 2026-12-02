package com.example.carrom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * One carrom room: two seats (white / black), the current game, and all the
 * rules about who may do what. It has no Spring dependency, so it can be
 * unit-tested with a fake {@link Client}.
 *
 * Seats are tied to a client-generated token (kept in the browser's
 * localStorage), NOT to the socket. That is what lets a phone that was
 * suspended in the background reconnect and take its old seat back.
 */
public class CarromRoom {

    /** A connected browser. The Spring layer wraps a WebSocketSession in this. */
    public interface Client {
        boolean isOpen();
        void send(String json) throws IOException;
        void close();
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_LOG = 60;

    private final String code;
    private CarromGame game = new CarromGame();
    private int gameNumber = 1;

    private String whiteToken, blackToken;
    private Client white, black;
    private int scoreW, scoreB;                              // running totals across games in this room
    private final List<String> log = new ArrayList<>();      // "w|text" / "b|text"
    private volatile long lastActive = System.currentTimeMillis();

    public CarromRoom(String code) {
        this.code = code;
    }

    public long getLastActive() { return lastActive; }

    public synchronized boolean hasConnectedClients() {
        return (white != null && white.isOpen()) || (black != null && black.isOpen());
    }

    // ------------------------------------------------------------------
    //  Actions
    // ------------------------------------------------------------------

    /** Seats the client. Returns "w", "b", or null if the room is full. */
    public synchronized String join(String token, Client c) {
        touch();
        String colour;
        if (token.equals(whiteToken)) {
            takeOver(white, c);
            white = c;
            colour = "w";
        } else if (token.equals(blackToken)) {
            takeOver(black, c);
            black = c;
            colour = "b";
        } else if (whiteToken == null) {
            whiteToken = token;
            white = c;
            colour = "w";
        } else if (blackToken == null) {
            blackToken = token;
            black = c;
            colour = "b";
        } else {
            return null;
        }
        sendJoined(c, colour);
        broadcast(null);
        return colour;
    }

    /** Striker x position on the baseline, aim direction (dx, dy in board coordinates) and power 0..1. */
    public synchronized void shoot(Client c, double x, double dx, double dy, double power) {
        touch();
        String colour = colourOf(c);
        if (colour == null) { error(c, "You are not seated in this room"); return; }
        if (blackToken == null) { error(c, "Waiting for an opponent to join"); return; }
        if (game.getResult() != null) { error(c, "The game is over"); return; }
        if (game.isWhiteToMove() != colour.equals("w")) { error(c, "It is not your turn"); return; }

        CarromGame.ShotResult r = game.shoot(x, dx, dy, power);
        if (r.error != null) { error(c, r.error); return; }

        CarromGame.Shot shot = r.shot;
        addLog(colour, String.join(" · ", shot.summary));
        if (game.getResult() != null) finishGame();
        broadcast(shot);
    }

    public synchronized void resign(Client c) {
        touch();
        String colour = colourOf(c);
        if (colour == null) return;
        if (blackToken == null || game.getResult() != null) { error(c, "Nothing to resign"); return; }
        game.resign(colour.equals("w"));
        addLog(colour, "Resigned");
        finishGame();
        broadcast(null);
    }

    /** Starts the next game. Only allowed once the current one has finished; colours swap. */
    public synchronized void newGame(Client c) {
        touch();
        if (colourOf(c) == null) return;
        if (game.getResult() == null) { error(c, "The current game is not finished yet"); return; }

        game = new CarromGame();
        gameNumber++;
        log.clear();

        String t = whiteToken; whiteToken = blackToken; blackToken = t;
        Client s = white; white = black; black = s;
        int sc = scoreW; scoreW = scoreB; scoreB = sc;   // totals follow the players, not the colours

        if (white != null) sendJoined(white, "w");
        if (black != null) sendJoined(black, "b");
        broadcast(null);
    }

    public synchronized void disconnect(Client c) {
        if (c == white) white = null;
        if (c == black) black = null;
        broadcast(null);   // tells the remaining player their opponent went offline
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private void touch() { lastActive = System.currentTimeMillis(); }

    private void finishGame() {
        if ("w".equals(game.getResult())) scoreW += game.getPoints();
        else scoreB += game.getPoints();
    }

    private void addLog(String colour, String text) {
        log.add(colour + "|" + text);
        while (log.size() > MAX_LOG) log.remove(0);
    }

    private String colourOf(Client c) {
        if (c == white) return "w";
        if (c == black) return "b";
        return null;
    }

    private void takeOver(Client old, Client fresh) {
        if (old != null && old != fresh && old.isOpen()) old.close();
    }

    private void sendJoined(Client c, String colour) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "joined");
        n.put("colour", colour);
        n.put("room", code);
        n.put("game", gameNumber);
        safeSend(c, n);
    }

    private void error(Client c, String message) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "error");
        n.put("message", message);
        safeSend(c, n);
    }

    /** Sends the state to both players; {@code shot} is attached (once) right after a shot so the phones can animate it. */
    private void broadcast(CarromGame.Shot shot) {
        ObjectNode shotNode = shot == null ? null : shotNode(shot);
        if (white != null) safeSend(white, stateFor("w", shotNode));
        if (black != null) safeSend(black, stateFor("b", shotNode));
    }

    private void safeSend(Client c, ObjectNode node) {
        try {
            if (c.isOpen()) c.send(MAPPER.writeValueAsString(node));
        } catch (IOException | RuntimeException ignored) {
            // A dead socket must never break the other player's update.
        }
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }

    private ObjectNode shotNode(CarromGame.Shot shot) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("fps", CarromGame.FPS);
        n.put("by", shot.byWhite ? "w" : "b");
        ArrayNode frames = n.putArray("frames");
        for (double[] f : shot.frames) {
            ArrayNode a = frames.addArray();
            for (double v : f) a.add(round1(v));
        }
        return n;
    }

    ObjectNode stateFor(String colour, ObjectNode shotNode) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "state");
        n.put("game", gameNumber);
        n.put("turn", game.isWhiteToMove() ? "w" : "b");
        n.put("result", game.getResult());
        n.put("reason", game.getReason());
        n.put("points", game.getPoints());
        n.put("scoreW", scoreW);
        n.put("scoreB", scoreB);
        n.put("leftW", game.coinsLeft(true));
        n.put("leftB", game.coinsLeft(false));
        n.put("whiteOn", white != null && white.isOpen());
        n.put("blackOn", black != null && black.isOpen());
        n.put("started", blackToken != null);

        String q;
        switch (game.getQueenState()) {
            case CarromGame.Q_PENDING -> q = game.isQueenPendingWhite() ? "pw" : "pb";
            case CarromGame.Q_WHITE -> q = "w";
            case CarromGame.Q_BLACK -> q = "b";
            default -> q = "board";
        }
        n.put("queen", q);

        // Final resting positions of the 19 coins (-100 = not on the board).
        ArrayNode pos = n.putArray("pos");
        for (int id = 0; id < CarromGame.COINS; id++) {
            boolean on = game.isOnBoard(id);
            pos.add(on ? round1(game.coinX(id)) : -100);
            pos.add(on ? round1(game.coinY(id)) : -100);
        }

        ArrayNode l = n.putArray("log");
        for (String s : log) l.add(s);

        if (shotNode != null) n.set("shot", shotNode);
        return n;
    }

    /** Exposed for tests. */
    List<String> logList() { return log; }
}
