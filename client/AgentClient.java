package client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebSocket client loop supporting practice and tournament modes, auto-reconnect,
 * fog-of-war board tracking, and the offline local viewer.
 */
public final class AgentClient {

    public interface AgentHandler {
        Object setupMatch(StartInfo start, Map<String, Object> tournamentState);
        Action onTurn(TurnState state, Object matchState, Map<String, Object> tournamentState);
        void onMatchEnd(EndInfo end, Object matchState, Map<String, Object> tournamentState);
    }

    @FunctionalInterface
    public interface SetupMatchFn {
        Object apply(StartInfo start, Map<String, Object> tournamentState);
    }

    @FunctionalInterface
    public interface TurnFn {
        Action apply(TurnState state, Object matchState, Map<String, Object> tournamentState);
    }

    @FunctionalInterface
    public interface EndMatchFn {
        void apply(EndInfo end, Object matchState, Map<String, Object> tournamentState);
    }

    private static final String CLOSE_SIGNAL = "__WS_CLOSED__";

    private AgentClient() {}

    /**
     * Run the agent using environment variables ({@code SERVER_URL}, {@code MODE},
     * {@code TEAM_NAME}, {@code TEAM_TOKEN}, {@code VIEWER_PORT}) and method references.
     */
    public static void run(SetupMatchFn setupMatch, TurnFn onTurn, EndMatchFn onMatchEnd) {
        run(setupMatch, onTurn, onMatchEnd, new LinkedHashMap<>());
    }

    /**
     * Run the agent using environment variables and a caller-provided persistent
     * {@code tournamentState} map.
     */
    public static void run(
        SetupMatchFn setupMatch,
        TurnFn onTurn,
        EndMatchFn onMatchEnd,
        Map<String, Object> tournamentState
    ) {
        run(
            env("SERVER_URL", "ws://localhost:8080/ws/agent"),
            env("MODE", "practice"),
            env("TEAM_NAME", "JavaStarter"),
            env("TEAM_TOKEN", ""),
            envInt("VIEWER_PORT", 3000),
            tournamentState,
            new AgentHandler() {
                @Override
                public Object setupMatch(StartInfo start, Map<String, Object> ts) {
                    return setupMatch.apply(start, ts);
                }

                @Override
                public Action onTurn(TurnState state, Object matchState, Map<String, Object> ts) {
                    return onTurn.apply(state, matchState, ts);
                }

                @Override
                public void onMatchEnd(EndInfo end, Object matchState, Map<String, Object> ts) {
                    onMatchEnd.apply(end, matchState, ts);
                }
            }
        );
    }

    public static void run(
        String serverUrl,
        String mode,
        String teamName,
        String teamToken,
        int viewerPort,
        AgentHandler handler
    ) {
        run(serverUrl, mode, teamName, teamToken, viewerPort, new LinkedHashMap<>(), handler);
    }

    private static void run(
        String serverUrl,
        String mode,
        String teamName,
        String teamToken,
        int viewerPort,
        Map<String, Object> tournamentState,
        AgentHandler handler
    ) {
        if (teamToken == null || teamToken.isBlank()) {
            throw new IllegalArgumentException("TEAM_TOKEN is required");
        }
        String resolvedToken = teamToken.trim();
        String wsUrl = normalizeWsUrl(serverUrl);

        LocalViewer viewer = LocalViewer.start(viewerPort);
        viewer.setMode(mode);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean holdViewerOnExit = new AtomicBoolean(false);
        CountDownLatch exitLatch = new CountDownLatch(1);

        Thread shutdownHook = new Thread(() -> {
            running.set(false);
            exitLatch.countDown();
            viewer.stop();
        }, "agent-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

        String activeMatchId = null;
        String activeResumeToken = null;
        BoardState board = null;
        TurnState lastTurnState = null;
        int retriedTurn = -1;
        Object matchState = null;
        long backoffMs = 1000L;

        try {
            while (running.get()) {
                BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
                StringBuilder textBuffer = new StringBuilder();
                WebSocket ws = null;

                try {
                    System.out.println("[Client] Connecting to " + wsUrl + " (mode=" + mode + ")");
                    ws = http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                            @Override
                            public void onOpen(WebSocket webSocket) {
                                webSocket.request(1);
                            }

                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                textBuffer.append(data);
                                if (last) {
                                    inbox.offer(textBuffer.toString());
                                    textBuffer.setLength(0);
                                }
                                webSocket.request(1);
                                return null;
                            }

                            @Override
                            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                                inbox.offer(CLOSE_SIGNAL);
                                return null;
                            }

                            @Override
                            public void onError(WebSocket webSocket, Throwable error) {
                                System.err.println("[Client] WebSocket error: " + error.getMessage());
                                inbox.offer(CLOSE_SIGNAL);
                            }
                        })
                        .join();

                    backoffMs = 1000L;

                    if (activeMatchId != null && activeResumeToken != null) {
                        Map<String, Object> resumeMsg = new LinkedHashMap<>();
                        resumeMsg.put("op", "resume");
                        resumeMsg.put("matchId", activeMatchId);
                        resumeMsg.put("resumeToken", activeResumeToken);
                        sendJson(ws, resumeMsg);
                        viewer.addEvent("Sent resume for match " + activeMatchId);
                    } else {
                        Map<String, Object> joinMsg = new LinkedHashMap<>();
                        joinMsg.put("op", "lobby_join");
                        joinMsg.put("token", resolvedToken);
                        sendJson(ws, joinMsg);
                        viewer.setStatus("LOBBY_JOINING");
                        viewer.addEvent("Joined lobby");
                    }

                    boolean sessionDone = false;
                    while (running.get() && !sessionDone) {
                        String raw = inbox.poll(30, TimeUnit.SECONDS);
                        if (raw == null) {
                            Map<String, Object> ping = new LinkedHashMap<>();
                            ping.put("op", "ping");
                            sendJson(ws, ping);
                            continue;
                        }
                        if (CLOSE_SIGNAL.equals(raw)) {
                            System.out.println("[Client] Connection closed by server.");
                            break;
                        }

                        Map<String, Object> msg = Json.parseObject(raw);
                        String op = Json.asString(msg, "op", "");

                        switch (op) {
                            case "waiting" -> {
                                String mId = Json.asString(msg, "matchId");
                                String you = Json.asString(msg, "you");
                                System.out.println("[Match] Waiting for opponent: matchId=" + mId + " seat=" + you);
                                viewer.setStatus("WAITING");
                                viewer.addEvent("Waiting for opponent (" + mId + ")");
                            }
                            case "start" -> {
                                StartInfo start = StartInfo.fromProtocol(msg);
                                activeMatchId = start.matchId;
                                activeResumeToken = start.resumeToken;
                                board = new BoardState(start);
                                lastTurnState = null;
                                retriedTurn = -1;
                                matchState = handler.setupMatch(start, tournamentState);
                                System.out.println("[Match] Started " + start.matchId + " as Seat " + start.you);
                                viewer.onMatchStart(start);
                            }
                            case "turn" -> {
                                if (board == null) {
                                    break;
                                }
                                TurnState state = TurnState.fromProtocol(msg, board);
                                lastTurnState = state;
                                Action action = null;
                                try {
                                    action = handler.onTurn(state, matchState, tournamentState);
                                } catch (Exception turnEx) {
                                    System.err.println("[Client] Error in onTurn (t=" + state.t + "): " + turnEx.getMessage());
                                }
                                if (action == null) {
                                    List<String> legal = state.board.legalMoves(state.pos, state.opp);
                                    action = Action.move(legal.isEmpty() ? "N" : legal.get(0));
                                }
                                sendJson(ws, action.toProtocolMap(state.t));
                                viewer.onTurn(state, action);
                            }
                            case "end" -> {
                                EndInfo end = EndInfo.fromProtocol(msg);
                                System.out.println("[Match] Ended: winner=" + end.winner + " reason=" + end.reason + " t=" + end.t);
                                handler.onMatchEnd(end, matchState, tournamentState);
                                viewer.onMatchEnd(end);
                                activeMatchId = null;
                                activeResumeToken = null;
                                board = null;
                                matchState = null;
                            }
                            case "lobby_waiting" -> {
                                int played = Json.asInt(msg, "played", 0);
                                int total = Json.asInt(msg, "totalOpponents", 0);
                                int queued = Json.asInt(msg, "queued", 0);
                                String status = Json.asString(msg, "status", "LOBBY");
                                System.out.println("[Lobby] status=" + status + " played=" + played + "/" + total + " queued=" + queued);
                                viewer.setStatus("LOBBY (" + played + "/" + total + ")");
                                viewer.addEvent("Lobby: " + status + " (" + played + "/" + total + ", queued=" + queued + ")");
                            }
                            case "lobby_done" -> {
                                int played = Json.asInt(msg, "played", 0);
                                int wins = Json.asInt(msg, "wins", 0);
                                int draws = Json.asInt(msg, "draws", 0);
                                int losses = Json.asInt(msg, "losses", 0);
                                int points = Json.asInt(msg, "points", 0);
                                System.out.println("[Lobby] Done! played=" + played + " W=" + wins + " D=" + draws + " L=" + losses + " pts=" + points);
                                viewer.setStatus("TOURNAMENT DONE (" + points + " pts)");
                                viewer.addEvent("Tournament complete: W=" + wins + " D=" + draws + " L=" + losses + " pts=" + points);
                                if (viewer.getPort() > 0) {
                                    holdViewerOnExit.set(true);
                                }
                                sessionDone = true;
                                running.set(false);
                            }
                            case "lobby_quarantined" -> {
                                String reason = Json.asString(msg, "reason", "UNKNOWN");
                                String errMsg = Json.asString(msg, "msg", "");
                                System.err.println("[Lobby] Quarantined: " + reason + " — " + errMsg);
                                viewer.setStatus("QUARANTINED (" + reason + ")");
                                viewer.addEvent("Quarantined: " + reason + " " + errMsg);
                                sessionDone = true;
                                running.set(false);
                            }
                            case "paused" -> {
                                String seat = Json.asString(msg, "seat", "?");
                                long graceMs = Json.asLong(msg, "graceMs", 0L);
                                System.out.println("[Match] Paused (seat " + seat + ", grace=" + graceMs + "ms)");
                                viewer.addEvent("Match paused: seat " + seat);
                            }
                            case "resumed" -> {
                                String seat = Json.asString(msg, "seat", "?");
                                System.out.println("[Match] Resumed (seat " + seat + ")");
                                viewer.addEvent("Match resumed: seat " + seat);
                            }
                            case "err" -> {
                                String code = Json.asString(msg, "code", "ERR");
                                String errMsg = Json.asString(msg, "msg", "");
                                System.err.println("[Server Error] " + code + ": " + errMsg);
                                viewer.addEvent("Error " + code + ": " + errMsg);
                                if ("INVALID_TEAM_TOKEN".equals(code)
                                        || "TEAM_INACTIVE".equals(code)
                                        || "SLOT_NOT_NOMINATED".equals(code)
                                        || "PRACTICE_DISABLED".equals(code)
                                        || "PRACTICE_BUDGET_EXCEEDED".equals(code)) {
                                    System.err.println("[Client] Fatal server error (" + code + "), exiting.");
                                    running.set(false);
                                    sessionDone = true;
                                } else if ("RATE_LIMITED".equals(code)
                                        || "PRACTICE_COOLDOWN".equals(code)
                                        || "SERVER_OVERLOADED".equals(code)) {
                                    Object raObj = msg.get("retryAfterMs");
                                    long waitMs = Math.max(
                                            250L,
                                            raObj instanceof Number ? ((Number) raObj).longValue() : 2000L
                                    );
                                    backoffMs = waitMs;
                                    if (activeMatchId == null) {
                                        try {
                                            Thread.sleep(waitMs);
                                            Map<String, Object> joinMsg = new LinkedHashMap<>();
                                            joinMsg.put("op", "lobby_join");
                                            joinMsg.put("token", resolvedToken);
                                            sendJson(ws, joinMsg);
                                        } catch (InterruptedException ie) {
                                            Thread.currentThread().interrupt();
                                            running.set(false);
                                            sessionDone = true;
                                        }
                                    }
                                } else if (!"ALREADY_ACTED".equals(code)
                                        && !"ACTION_ALREADY_SUBMITTED".equals(code)
                                        && !"WRONG_TURN".equals(code)
                                        && lastTurnState != null
                                        && msg.get("t") instanceof Number
                                        && ((Number) msg.get("t")).intValue() == lastTurnState.t
                                        && retriedTurn != lastTurnState.t) {
                                    List<String> legal = lastTurnState.board.legalMoves(lastTurnState.pos, lastTurnState.opp);
                                    if (!legal.isEmpty()) {
                                        retriedTurn = lastTurnState.t;
                                        Map<String, Object> fallback = new LinkedHashMap<>();
                                        fallback.put("op", "act");
                                        fallback.put("t", lastTurnState.t);
                                        fallback.put("move", legal.get(0));
                                        sendJson(ws, fallback);
                                        viewer.addEvent("Fallback move " + legal.get(0) + " sent for t=" + lastTurnState.t);
                                    }
                                }
                            }
                            case "pong" -> {
                                // Keepalive ack
                            }
                            default -> System.out.println("[Client] Unhandled op: " + op);
                        }
                    }
                } catch (Exception e) {
                    if (running.get()) {
                        System.err.println("[Client] Connection error: " + e.getMessage());
                        viewer.addEvent("Disconnected: " + e.getMessage());
                    }
                } finally {
                    if (ws != null) {
                        try {
                            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(1, TimeUnit.SECONDS);
                        } catch (Exception ignored) {}
                    }
                }

                if (running.get()) {
                    try {
                        System.out.println("[Client] Reconnecting in " + backoffMs + "ms...");
                        Thread.sleep(backoffMs);
                        backoffMs = Math.min(5000L, backoffMs * 2);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            if (holdViewerOnExit.get() && viewer.getPort() > 0) {
                System.out.println("[Viewer] View match replay at http://127.0.0.1:" + viewer.getPort() + "/ (press Ctrl+C to exit)");
                try {
                    exitLatch.await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {}
            viewer.stop();
        }
    }

    private static String normalizeWsUrl(String serverUrl) {
        String trimmed = serverUrl == null ? "" : serverUrl.trim();
        if (trimmed.isEmpty()) {
            trimmed = "ws://localhost:8080/ws/agent";
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.startsWith("http://")) {
            trimmed = "ws://" + trimmed.substring(7);
        } else if (trimmed.startsWith("https://")) {
            trimmed = "wss://" + trimmed.substring(8);
        }
        if (!trimmed.endsWith("/ws/agent")) {
            trimmed = trimmed + "/ws/agent";
        }
        return trimmed;
    }

    private static void sendJson(WebSocket ws, Map<String, Object> payload) {
        ws.sendText(Json.stringify(payload), true).join();
    }

    private static String env(String key, String defaultVal) {
        String val = System.getenv(key);
        return (val != null && !val.isBlank()) ? val : defaultVal;
    }

    private static int envInt(String key, int defaultVal) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }
}
