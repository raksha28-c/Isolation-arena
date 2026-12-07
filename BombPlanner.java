import client.Action;
import client.BoardState;
import client.TurnState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Bomb pickup, blast, and escape analysis for a single observed turn.
 */
public final class BombPlanner {

    private static final int MIN_COUNTDOWN = 2;
    private static final int MAX_COUNTDOWN = 5;

    private BombPlanner() {
    }

    /**
     * Returns whether a legal move would collect the available center bomb.
     */
    public static boolean willPickUpOnMove(TurnState state, String direction) {
        if (state == null || direction == null || state.board == null
            || !isPosition(state.pos, state.board.size)
            || (state.opp != null && !isPosition(state.opp, state.board.size))
            || !BoardState.DIRECTIONS.contains(direction)
            || !state.pickup || state.hasBomb || !state.board.isLegalMove(state.pos, direction, state.opp)) {
            return false;
        }

        int[] destination = BoardState.simulateMove(state.pos, direction);
        int center = state.board.size / 2;
        return destination[0] == center && destination[1] == center;
    }

    /**
     * Returns the in-bounds cells in the bomb's 3x3 blast area.
     */
    public static List<int[]> blastCells(int[] center, int boardSize) {
        if (!isPosition(center, boardSize)) {
            throw new IllegalArgumentException("Bomb center must be inside the board");
        }

        List<int[]> cells = new ArrayList<>(9);
        for (int row = Math.max(0, center[0] - 1); row <= Math.min(boardSize - 1, center[0] + 1); row++) {
            for (int col = Math.max(0, center[1] - 1); col <= Math.min(boardSize - 1, center[1] + 1); col++) {
                cells.add(new int[] { row, col });
            }
        }
        return Collections.unmodifiableList(cells);
    }

    /**
     * Returns whether a position is affected by the 3x3 blast centered at {@code bombPos}.
     */
    public static boolean isInBlast(int[] bombPos, int[] position) {
        return hasCoordinate(bombPos)
            && hasCoordinate(position)
            && Math.abs((long) bombPos[0] - position[0]) <= 1
            && Math.abs((long) bombPos[1] - position[1]) <= 1;
    }

    /**
     * Plans the shortest supported fuse for which a trail-aware escape route exists.
     * Unseen cells are treated as traversable and flagged on the returned plan.
     * An empty result means no escape route was found from this turn's known board.
     */
    public static Optional<Plan> plan(TurnState state) {
        if (state == null || !state.hasBomb || state.pos == null || state.board == null
            || !isPosition(state.pos, state.board.size)) {
            return Optional.empty();
        }

        for (int countdown = MIN_COUNTDOWN; countdown <= MAX_COUNTDOWN; countdown++) {
            List<String> route = findEscapeRoute(
                state.board,
                state.pos,
                state.opp,
                state.pos,
                countdown
            );
            if (route == null) {
                continue;
            }

            int[] opponent = state.opp;
            boolean opponentKnown = isPosition(opponent, state.board.size);
            boolean opponentInBlast = opponentKnown && isInBlast(state.pos, opponent);
            int opponentEscapeDestinations = opponentInBlast
                ? countEscapeDestinations(state.board, opponent, state.pos, state.pos, countdown)
                : 0;
            return Optional.of(new Plan(
                countdown,
                route,
                routeUsesUnseenCells(state.board, state.pos, route),
                opponentKnown,
                opponentInBlast,
                opponentEscapeDestinations
            ));
        }
        return Optional.empty();
    }

    private static List<String> findEscapeRoute(
        BoardState board,
        int[] start,
        int[] firstMoveBlocker,
        int[] bombPos,
        int movesAvailable
    ) {
        boolean[][] visited = new boolean[board.size][board.size];
        visited[start[0]][start[1]] = true;
        List<String> route = new ArrayList<>(movesAvailable);
        return searchEscapeRoute(board, start, firstMoveBlocker, bombPos, movesAvailable, visited, route)
            ? List.copyOf(route)
            : null;
    }

    private static boolean searchEscapeRoute(
        BoardState board,
        int[] current,
        int[] firstMoveBlocker,
        int[] bombPos,
        int movesRemaining,
        boolean[][] visited,
        List<String> route
    ) {
        if (movesRemaining == 0) {
            return !isInBlast(bombPos, current);
        }

        for (String direction : BoardState.DIRECTIONS) {
            int[] next = BoardState.simulateMove(current, direction);
            if (!board.inBounds(next[0], next[1])
                || board.isBlocked(next[0], next[1])
                || visited[next[0]][next[1]]
                || (route.isEmpty()
                    && samePosition(next, firstMoveBlocker))) {
                continue;
            }

            visited[current[0]][current[1]] = true;
            route.add(direction);
            if (searchEscapeRoute(
                board,
                next,
                firstMoveBlocker,
                bombPos,
                movesRemaining - 1,
                visited,
                route
            )) {
                return true;
            }
            route.remove(route.size() - 1);
            visited[next[0]][next[1]] = false;
        }
        return false;
    }

    private static int countEscapeDestinations(
        BoardState board,
        int[] start,
        int[] firstMoveBlocker,
        int[] bombPos,
        int movesAvailable
    ) {
        boolean[][] visited = new boolean[board.size][board.size];
        boolean[][] destinations = new boolean[board.size][board.size];
        visited[start[0]][start[1]] = true;
        countEscapeDestinations(
            board,
            start,
            firstMoveBlocker,
            bombPos,
            movesAvailable,
            true,
            visited,
            destinations
        );

        int count = 0;
        for (int row = 0; row < board.size; row++) {
            for (int col = 0; col < board.size; col++) {
                if (destinations[row][col]) {
                    count++;
                }
            }
        }
        return count;
    }

    private static void countEscapeDestinations(
        BoardState board,
        int[] current,
        int[] firstMoveBlocker,
        int[] bombPos,
        int movesRemaining,
        boolean firstMove,
        boolean[][] visited,
        boolean[][] destinations
    ) {
        if (movesRemaining == 0) {
            if (!isInBlast(bombPos, current)) {
                destinations[current[0]][current[1]] = true;
            }
            return;
        }

        for (String direction : BoardState.DIRECTIONS) {
            int[] next = BoardState.simulateMove(current, direction);
            if (!board.inBounds(next[0], next[1])
                || board.isBlocked(next[0], next[1])
                || visited[next[0]][next[1]]
                || (firstMove && samePosition(next, firstMoveBlocker))) {
                continue;
            }

            visited[next[0]][next[1]] = true;
            countEscapeDestinations(
                board,
                next,
                firstMoveBlocker,
                bombPos,
                movesRemaining - 1,
                false,
                visited,
                destinations
            );
            visited[next[0]][next[1]] = false;
        }
    }

    private static boolean isPosition(int[] position, int boardSize) {
        return boardSize > 0
            && position != null
            && position.length >= 2
            && position[0] >= 0
            && position[1] >= 0
            && position[0] < boardSize
            && position[1] < boardSize;
    }

    private static boolean hasCoordinate(int[] position) {
        return position != null && position.length >= 2 && position[0] >= 0 && position[1] >= 0;
    }

    private static boolean routeUsesUnseenCells(BoardState board, int[] start, List<String> route) {
        int[] position = start.clone();
        for (String direction : route) {
            position = BoardState.simulateMove(position, direction);
            if (!board.isSeen(position[0], position[1])) {
                return true;
            }
        }
        return false;
    }

    private static boolean samePosition(int[] left, int[] right) {
        return left != null
            && right != null
            && right.length >= 2
            && left[0] == right[0]
            && left[1] == right[1];
    }

    public static final class Plan {
        public final int countdown;
        public final int escapeMoves;
        public final List<String> escapeRoute;
        public final boolean escapeUsesUnseenCells;
        public final boolean opponentPositionKnown;
        public final boolean opponentInBlast;
        public final int opponentEscapeDestinations;

        private Plan(
            int countdown,
            List<String> escapeRoute,
            boolean escapeUsesUnseenCells,
            boolean opponentPositionKnown,
            boolean opponentInBlast,
            int opponentEscapeDestinations
        ) {
            this.countdown = countdown;
            this.escapeMoves = escapeRoute.size();
            this.escapeRoute = Collections.unmodifiableList(new ArrayList<>(escapeRoute));
            this.escapeUsesUnseenCells = escapeUsesUnseenCells;
            this.opponentPositionKnown = opponentPositionKnown;
            this.opponentInBlast = opponentInBlast;
            this.opponentEscapeDestinations = opponentEscapeDestinations;
        }

        public Action toAction() {
            return Action.placeBomb(countdown);
        }
    }
}