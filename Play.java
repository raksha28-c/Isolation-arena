import static client.Action.move;

import client.Action;
import client.AgentClient;
import client.EndInfo;
import client.StartInfo;
import client.TurnState;
import java.util.LinkedHashMap;
import java.util.Map;

/*
 * AgentWars Java Starter — edit setupMatch, onTurn, and onMatchEnd.
 *
 * Configure SERVER_URL, TEAM_NAME, TEAM_TOKEN, and VIEWER_PORT via environment variables.
 * Do NOT modify files inside client/.
 *
 * Available Actions (returned by onTurn):
 *
 * 1. move(direction)
 *    Moves your agent 1 tile in the given compass direction:
 *    "N", "NE", "E", "SE", "S", "SW", "W", or "NW".
 *    - Leaves a permanent trail on the tile you moved from.
 *    - Cannot move out of bounds, into obstacles, into existing trails,
 *      or onto the opponent's current tile (state.board.legalMoves(...) lists valid moves).
 *    - Stepping onto the center tile [4, 4] when state.pickup is true
 *      picks up the bomb (state.hasBomb becomes true).
 *
 * 2. placeBomb(countdown)
 *    Places a bomb on your current tile with a fuse of 2, 3, 4, or 5 turns.
 *    - Requires state.hasBomb to be true (otherwise the server rejects it).
 *    - Consumes your turn: you stay in place and do not leave a new trail.
 *    - When the countdown reaches 0, it detonates in a 3x3 blast centered on
 *      the bomb's tile, destroying trails and obstacles and eliminating any agent
 *      caught inside (hitting both agents results in a draw).
 */
public class Play {

    // Persistent state shared across all matches in a session.
    private static final Map<String, Object> TOURNAMENT_STATE = new LinkedHashMap<>();

    public static void main(String[] args) {
        AgentClient.run(Play::setupMatch, Play::onTurn, Play::onMatchEnd, TOURNAMENT_STATE);
    }

    /**
     * Called once at the beginning of each match.
     *
     * @param start initial match metadata and obstacle layout
     * @param tournamentState persistent state shared across all matches
     * @return any per-match state object you want passed to {@code onTurn} and {@code onMatchEnd}
     */
    public static Object setupMatch(StartInfo start, Map<String, Object> tournamentState) {
        Map<String, Object> matchState = new LinkedHashMap<>();
        matchState.put("you", start.you);
        matchState.put("matchId", start.matchId);
        return matchState;
    }

    /**
     * Called on every turn. Return {@code move(direction)} or {@code placeBomb(countdown)}
     * before {@code state.deadlineMs}.
     */
    public static Action onTurn(
        TurnState state,
        Object matchState,
        Map<String, Object> tournamentState
    ) {
        String chosen = ArenaEvaluator.chooseMove(state);
        if (chosen == null) {
            return move("N");
        }
        return move(chosen);
    }

    /**
     * Called when a match ends. Update {@code tournamentState} to track stats across matches.
     */
    @SuppressWarnings("unchecked")
    public static void onMatchEnd(
        EndInfo end,
        Object matchState,
        Map<String, Object> tournamentState
    ) {
        Map<String, Object> ms = (Map<String, Object>) matchState;
        String you = ms != null ? (String) ms.get("you") : null;

        int played = (int) tournamentState.getOrDefault("played", 0) + 1;
        int wins = (int) tournamentState.getOrDefault("wins", 0) + (end.didWin(you) ? 1 : 0);
        int draws = (int) tournamentState.getOrDefault("draws", 0) + (end.isDraw() ? 1 : 0);
        int losses = (int) tournamentState.getOrDefault("losses", 0)
            + (!end.isDraw() && !end.didWin(you) ? 1 : 0);

        tournamentState.put("played", played);
        tournamentState.put("wins", wins);
        tournamentState.put("draws", draws);
        tournamentState.put("losses", losses);

        System.out.println("[Stats] played=" + played + " W=" + wins + " D=" + draws + " L=" + losses);
    }
}
