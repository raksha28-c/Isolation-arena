package client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Offline localhost HTTP + SSE viewer on {@code VIEWER_PORT} (default 3000, auto-fallback 3001+).
 * Set port to 0 to disable.
 */
public final class LocalViewer {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final HttpServer server;
    private final ExecutorService executor;
    private final int port;
    private final byte[] viewerHtmlBytes;
    private final CopyOnWriteArrayList<OutputStream> sseClients = new CopyOnWriteArrayList<>();

    private String status = "idle";
    private String mode = "tournament";
    private String matchId = null;
    private String you = null;
    private int size = 9;
    private int maxStrikes = 3;
    private long turnTimeoutMs = 5000;
    private int[] oppStart = null;
    private List<int[]> obstacles = new ArrayList<>();
    private Map<String, Object> endInfo = null;
    private final List<Map<String, Object>> frames = new ArrayList<>();
    private final List<Map<String, Object>> events = new ArrayList<>();

    private LocalViewer(HttpServer server, ExecutorService executor, int port, byte[] viewerHtmlBytes) {
        this.server = server;
        this.executor = executor;
        this.port = port;
        this.viewerHtmlBytes = viewerHtmlBytes;
    }

    public static LocalViewer start(int requestedPort) {
        if (requestedPort <= 0) {
            System.out.println("[Viewer] Disabled (VIEWER_PORT=" + requestedPort + ")");
            return new LocalViewer(null, null, 0, new byte[0]);
        }

        byte[] html = loadViewerHtml();
        HttpServer srv = null;
        int boundPort = requestedPort;
        for (int offset = 0; offset < 25; offset++) {
            int candidate = requestedPort + offset;
            try {
                srv = HttpServer.create(new InetSocketAddress("127.0.0.1", candidate), 0);
                boundPort = candidate;
                break;
            } catch (BindException e) {
                // Port in use; try next port
            } catch (IOException e) {
                System.err.println("[Viewer] Failed to bind port " + candidate + ": " + e.getMessage());
                break;
            }
        }

        if (srv == null) {
            System.err.println("[Viewer] Could not bind any port starting at " + requestedPort + "; continuing without viewer.");
            return new LocalViewer(null, null, 0, html);
        }

        ExecutorService exec = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "local-viewer");
            t.setDaemon(true);
            return t;
        });

        LocalViewer viewer = new LocalViewer(srv, exec, boundPort, html);
        srv.setExecutor(exec);
        srv.createContext("/", viewer::handleRoot);
        srv.createContext("/state", viewer::handleState);
        srv.createContext("/events", viewer::handleEvents);
        srv.start();
        System.out.println("[Viewer] http://127.0.0.1:" + boundPort + "/");
        return viewer;
    }

    public int getPort() {
        return port;
    }

    public synchronized void setStatus(String status) {
        this.status = status;
        broadcast();
    }

    public synchronized void setMode(String mode) {
        this.mode = (mode != null && !mode.isBlank()) ? mode : "tournament";
        broadcast();
    }

    public synchronized void addEvent(String message) {
        addEvent("info", message);
    }

    public synchronized void addEvent(String type, String message) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", LocalTime.now().format(TIME_FMT));
        entry.put("type", type);
        entry.put("message", message);
        events.add(entry);
        if (events.size() > 200) {
            events.remove(0);
        }
        broadcast();
    }

    public synchronized void onMatchStart(StartInfo start) {
        this.status = "running";
        this.matchId = start.matchId;
        this.you = start.you;
        this.size = start.size;
        this.maxStrikes = start.maxStrikes;
        this.turnTimeoutMs = start.turnTimeoutMs;
        this.oppStart = start.oppStart;
        this.obstacles = new ArrayList<>(start.obstacles);
        this.endInfo = null;
        this.frames.clear();
        addEvent("start", "Match started: " + start.matchId + " (Seat " + start.you + ")");
    }

    public synchronized void onTurn(TurnState turn, Action chosenAction) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("t", turn.t);
        snap.put("pos", turn.pos);
        snap.put("opp", turn.opp);
        snap.put("oppLastSeen", turn.board.getLastKnownOpp());
        snap.put("oppLastSeenTurn", turn.opp != null ? turn.t : 0);
        snap.put("visibleTrails", turn.trails);
        snap.put("knownTrails", turn.board.getAllKnownTrails());
        snap.put("pickup", turn.pickup);
        snap.put("hasBomb", turn.hasBomb);
        snap.put("strikes", turn.strikes);
        snap.put("deadlineMs", turn.deadlineMs);
        snap.put("legalMoves", turn.board.legalMoves(turn.pos, turn.opp));
        if (chosenAction != null) {
            String label = "MOVE".equals(chosenAction.type)
                ? "MOVE " + chosenAction.direction
                : "BOMB cd=" + chosenAction.countdown;
            snap.put("chosenAction", label);
        }

        if (turn.placed != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("pos", turn.placed.pos);
            p.put("pt", turn.placed.pt);
            if (turn.placed.cd != null) {
                p.put("cd", turn.placed.cd);
            }
            snap.put("placed", p);
        } else {
            snap.put("placed", null);
        }

        frames.add(snap);
        broadcast();
    }

    public synchronized void onMatchEnd(EndInfo end) {
        String outcome = end.isDraw() ? "DRAW" : (end.didWin(you) ? "WIN" : "LOSS");
        this.status = "finished";
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("matchId", matchId != null ? matchId : "");
        info.put("winner", end.winner);
        info.put("reason", end.reason);
        info.put("t", end.t);
        info.put("you", you);
        info.put("won", end.didWin(you));
        info.put("draw", end.isDraw());
        info.put("finalBoard", end.finalBoard);
        this.endInfo = info;
        addEvent("end", "Match ended: " + outcome + " (" + end.reason + ") at turn " + end.t);
    }

    public void stop() {
        for (OutputStream os : sseClients) {
            try {
                os.close();
            } catch (IOException ignored) {}
        }
        sseClients.clear();
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private synchronized String buildStateJson() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", status);
        state.put("mode", mode);
        state.put("matchId", matchId);
        state.put("you", you);
        state.put("size", size);
        state.put("maxStrikes", maxStrikes);
        state.put("turnTimeoutMs", turnTimeoutMs);
        state.put("oppStart", oppStart);
        state.put("obstacles", obstacles);
        state.put("frames", frames);
        state.put("endInfo", endInfo);
        state.put("events", events);
        return Json.stringify(state);
    }

    private void broadcast() {
        if (server == null || sseClients.isEmpty()) {
            return;
        }
        byte[] payload = ("data: " + buildStateJson() + "\n\n").getBytes(StandardCharsets.UTF_8);
        for (OutputStream os : sseClients) {
            try {
                os.write(payload);
                os.flush();
            } catch (IOException e) {
                sseClients.remove(os);
                try {
                    os.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private void handleRoot(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, viewerHtmlBytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(viewerHtmlBytes);
        }
    }

    private void handleState(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        byte[] body = buildStateJson().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.sendResponseHeaders(200, 0);

        OutputStream os = ex.getResponseBody();
        byte[] initial = ("data: " + buildStateJson() + "\n\n").getBytes(StandardCharsets.UTF_8);
        try {
            os.write(initial);
            os.flush();
            sseClients.add(os);
        } catch (IOException e) {
            try {
                os.close();
            } catch (IOException ignored) {}
        }
    }

    private static byte[] loadViewerHtml() {
        try (InputStream is = LocalViewer.class.getResourceAsStream("/client/viewer.html")) {
            if (is != null) {
                return is.readAllBytes();
            }
        } catch (IOException ignored) {}
        try {
            Path p = Path.of("client", "viewer.html");
            if (Files.exists(p)) {
                return Files.readAllBytes(p);
            }
            Path parentFallback = Path.of("..", "client", "viewer.html");
            if (Files.exists(parentFallback)) {
                return Files.readAllBytes(parentFallback);
            }
        } catch (IOException ignored) {}
        return "<html><body><h1>viewer.html not found</h1></body></html>".getBytes(StandardCharsets.UTF_8);
    }
}
