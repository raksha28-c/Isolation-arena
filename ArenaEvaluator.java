import client.BoardState;
import client.TurnState;

/**
 * Ranks legal moves by reachable space and short-term mobility.
 */
public final class ArenaEvaluator {

    private static final int[] ROW_DELTA = { -1, -1, 0, 1, 1, 1, 0, -1 };
    private static final int[] COL_DELTA = { 0, 1, 1, 1, 0, -1, -1, -1 };

    private ArenaEvaluator() {}

    /**
     * Returns the best legal direction, or null when no legal move exists.
     */
    public static String chooseMove(TurnState state) {
        String bestMove = null;
        int bestScore = Integer.MIN_VALUE;

        for (String direction : state.board.legalMoves(state.pos, state.opp)) {
            int[] landing = BoardState.simulateMove(state.pos, direction);
            int score = scoreMove(state, landing);
            if (score > bestScore) {
                bestScore = score;
                bestMove = direction;
            }
        }

        return bestMove;
    }

    private static int scoreMove(TurnState state, int[] landing) {
        BoardState board = state.board;
        int[] previousPosition = state.pos;
        int firstArea = reachableArea(board, landing, previousPosition, null, state.opp);
        int firstExits = mobility(board, landing, previousPosition, null, state.opp);

        int bestFollowUpArea = 0;
        int bestFollowUpExits = 0;
        boolean hasFollowUp = false;
        for (int i = 0; i < ROW_DELTA.length; i++) {
            int[] followUp = {
                landing[0] + ROW_DELTA[i],
                landing[1] + COL_DELTA[i]
            };
            if (isBlocked(board, followUp[0], followUp[1], previousPosition, null, state.opp)) {
                continue;
            }

            hasFollowUp = true;
            int area = reachableArea(board, followUp, previousPosition, landing, state.opp);
            int exits = mobility(board, followUp, previousPosition, landing, state.opp);
            if (area > bestFollowUpArea || (area == bestFollowUpArea && exits > bestFollowUpExits)) {
                bestFollowUpArea = area;
                bestFollowUpExits = exits;
            }
        }

        int score = firstArea * 10 + bestFollowUpArea * 6 + firstExits * 3 + bestFollowUpExits;
        if (firstExits == 0) {
            score -= 10_000;
        } else if (firstExits == 1) {
            score -= 20;
        }
        if (!hasFollowUp) {
            score -= 10_000;
        } else if (bestFollowUpExits == 0) {
            score -= 250;
        }

        if (state.pickup && landing[0] == 4 && landing[1] == 4) {
            score += 25;
        }
        return score;
    }

    private static int reachableArea(
        BoardState board,
        int[] start,
        int[] blockedA,
        int[] blockedB,
        int[] opponent
    ) {
        if (isBlocked(board, start[0], start[1], blockedA, blockedB, opponent)) {
            return 0;
        }

        int size = board.size;
        boolean[][] visited = new boolean[size][size];
        int[] queue = new int[size * size];
        int head = 0;
        int tail = 0;
        queue[tail++] = start[0] * size + start[1];
        visited[start[0]][start[1]] = true;

        while (head < tail) {
            int cell = queue[head++];
            int row = cell / size;
            int col = cell % size;
            for (int i = 0; i < ROW_DELTA.length; i++) {
                int nextRow = row + ROW_DELTA[i];
                int nextCol = col + COL_DELTA[i];
                if (!board.inBounds(nextRow, nextCol)
                    || visited[nextRow][nextCol]
                    || isBlocked(board, nextRow, nextCol, blockedA, blockedB, opponent)) {
                    continue;
                }
                visited[nextRow][nextCol] = true;
                queue[tail++] = nextRow * size + nextCol;
            }
        }

        return tail;
    }

    private static int mobility(
        BoardState board,
        int[] position,
        int[] blockedA,
        int[] blockedB,
        int[] opponent
    ) {
        int count = 0;
        for (int i = 0; i < ROW_DELTA.length; i++) {
            int row = position[0] + ROW_DELTA[i];
            int col = position[1] + COL_DELTA[i];
            if (!isBlocked(board, row, col, blockedA, blockedB, opponent)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isBlocked(
        BoardState board,
        int row,
        int col,
        int[] blockedA,
        int[] blockedB,
        int[] opponent
    ) {
        return matches(row, col, blockedA)
            || matches(row, col, blockedB)
            || matches(row, col, opponent)
            || board.isBlocked(row, col);
    }

    private static boolean matches(int row, int col, int[] position) {
        return position != null && position[0] == row && position[1] == col;
    }
}
