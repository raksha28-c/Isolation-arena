import static client.Action.move;

import client.Action;
import client.AgentClient;
import client.BoardState;
import client.EndInfo;
import client.StartInfo;
import client.TurnState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    private static final class MatchContext {
        private final String you;
        private int[] escapeBombPosition;
        private int[] expectedEscapePosition;
        private final List<String> escapeRoute = new ArrayList<>();
        private final CompetitiveStrategy.Memory strategyMemory;

        private MatchContext(String you, int boardSize) {
            this.you = you;
            this.strategyMemory = new CompetitiveStrategy.Memory(boardSize);
        }

        private void startEscapePlan(int[] bombPosition, List<String> route) {
            escapeBombPosition = bombPosition.clone();
            expectedEscapePosition = bombPosition.clone();
            escapeRoute.clear();
            escapeRoute.addAll(route);
        }

        private void clearEscapePlan() {
            escapeBombPosition = null;
            expectedEscapePosition = null;
            escapeRoute.clear();
        }
    }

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
        return new MatchContext(start.you, start.size);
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
        MatchContext context = matchState instanceof MatchContext ? (MatchContext) matchState : null;
        if (context != null) {
            Action escapeAction = continueBombEscape(state, context);
            if (escapeAction != null) {
                return escapeAction;
            }
            Action threatAction = escapeOpponentBomb(state, context);
            if (threatAction != null) {
                return threatAction;
            }
        }

        OpponentModel.MoveEstimate opponentMoves = OpponentModel.estimateMoves(state);
        if (state.hasBomb && context != null) {
            Optional<BombPlanner.Plan> plan = BombPlanner.plan(state);
            if (plan.isPresent() && shouldPlaceBomb(state, plan.get(), opponentMoves)) {
                context.startEscapePlan(state.pos, plan.get().escapeRoute);
                return plan.get().toAction();
            }
        }

        String chosen = CompetitiveStrategy.chooseMove(
            state,
            context != null ? context.strategyMemory : new CompetitiveStrategy.Memory(state.board.size)
        );
        if (chosen == null) {
            return move("N");
        }
        return move(chosen);
    }

    /**
     * Called when a match ends. Update {@code tournamentState} to track stats across matches.
     */
    public static void onMatchEnd(
        EndInfo end,
        Object matchState,
        Map<String, Object> tournamentState
    ) {
        String you = matchState instanceof MatchContext
            ? ((MatchContext) matchState).you
            : null;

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

    private static boolean shouldPlaceBomb(
        TurnState state,
        BombPlanner.Plan plan,
        OpponentModel.MoveEstimate opponentMoves
    ) {
        if (plan.escapeUsesUnseenCells
            || !plan.opponentPositionKnown
            || !plan.opponentInBlast
            || plan.opponentEscapeDestinations != 0
            || !opponentMoves.positionKnown) {
            return false;
        }
        return true;
    }

    private static Action continueBombEscape(TurnState state, MatchContext context) {
        if (context.escapeBombPosition == null) {
            return null;
        }

        if (state.placed == null
            || !samePosition(state.placed.pos, context.escapeBombPosition)
            || !samePosition(state.pos, context.expectedEscapePosition)) {
            context.clearEscapePlan();
            return null;
        }

        if (context.escapeRoute.isEmpty()) {
            return emergencyBombEscape(state, context);
        }

        String direction = context.escapeRoute.get(0);
        if (!state.board.isLegalMove(state.pos, direction, state.opp)) {
            List<String> replacementRoute = findEscapeRoute(
                state,
                context.escapeBombPosition,
                context.escapeRoute.size()
            );
            if (replacementRoute == null) {
                return emergencyBombEscape(state, context);
            }
            context.escapeRoute.clear();
            context.escapeRoute.addAll(replacementRoute);
            direction = context.escapeRoute.get(0);
        }

        context.escapeRoute.remove(0);
        context.expectedEscapePosition = BoardState.simulateMove(state.pos, direction);
        return move(direction);
    }

    private static Action escapeOpponentBomb(TurnState state, MatchContext context) {
        if (state.placed == null || state.placed.pos == null
            || !BombPlanner.isInBlast(state.placed.pos, state.pos)) {
            return null;
        }
        if (context.escapeBombPosition == null) {
            int moves = state.placed.cd != null ? Math.max(1, state.placed.cd) : 5;
            List<String> route = findEscapeRoute(state, state.placed.pos, moves);
            if (route != null && routeIsKnown(state, route)) {
                context.startEscapePlan(state.placed.pos, route);
            } else {
                return emergencyBombEscape(state, state.placed.pos);
            }
        }
        return continueBombEscape(state, context);
    }

    private static boolean routeIsKnown(TurnState state, List<String> route) {
        int[] position = state.pos.clone();
        for (String direction : route) {
            position = BoardState.simulateMove(position, direction);
            if (!state.board.isSeen(position[0], position[1])) {
                return false;
            }
        }
        return true;
    }

    private static Action emergencyBombEscape(TurnState state, MatchContext context) {
        Action action = emergencyBombEscape(state, context.escapeBombPosition);
        if (action == null) {
            context.clearEscapePlan();
        }
        return action;
    }

    private static Action emergencyBombEscape(TurnState state, int[] bombPosition) {
        String bestDirection = null;
        int bestDistance = -1;
        for (String direction : state.board.legalMoves(state.pos, state.opp)) {
            int[] destination = BoardState.simulateMove(state.pos, direction);
            int distance = Math.max(
                Math.abs(destination[0] - bombPosition[0]),
                Math.abs(destination[1] - bombPosition[1])
            );
            if (distance > bestDistance) {
                bestDistance = distance;
                bestDirection = direction;
            }
        }

        if (bestDirection == null) {
            return null;
        }

        return move(bestDirection);
    }

    private static List<String> findEscapeRoute(TurnState state, int[] bombPosition, int movesAvailable) {
        if (movesAvailable <= 0 || state.pos == null) {
            return null;
        }

        boolean[][] visited = new boolean[state.board.size][state.board.size];
        List<String> route = new ArrayList<>(movesAvailable);
        visited[state.pos[0]][state.pos[1]] = true;
        return searchEscapeRoute(state, state.pos, bombPosition, movesAvailable, visited, route)
            ? route
            : null;
    }

    private static boolean searchEscapeRoute(
        TurnState state,
        int[] current,
        int[] bombPosition,
        int movesRemaining,
        boolean[][] visited,
        List<String> route
    ) {
        if (movesRemaining == 0) {
            return !BombPlanner.isInBlast(bombPosition, current);
        }

        for (String direction : BoardState.DIRECTIONS) {
            int[] next = BoardState.simulateMove(current, direction);
            if (!state.board.inBounds(next[0], next[1])
                || state.board.isBlocked(next[0], next[1])
                || visited[next[0]][next[1]]
                || (state.opp != null && samePosition(next, state.opp))) {
                continue;
            }

            visited[next[0]][next[1]] = true;
            route.add(direction);
            if (searchEscapeRoute(state, next, bombPosition, movesRemaining - 1, visited, route)) {
                return true;
            }
            route.remove(route.size() - 1);
            visited[next[0]][next[1]] = false;
        }
        return false;
    }

    private static boolean samePosition(int[] left, int[] right) {
        return left != null
            && right != null
            && left.length >= 2
            && right.length >= 2
            && left[0] == right[0]
            && left[1] == right[1];
    }
}
