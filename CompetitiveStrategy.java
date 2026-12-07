import client.BoardState;
import client.TurnState;
import java.util.Arrays;
import java.util.List;

/** Bounded simultaneous-move search with territory and survival-capacity evaluation. */
public final class CompetitiveStrategy {

    private static final int SEARCH_DEPTH = 2;
    private static final int NODE_LIMIT = 7_500;
    private static final double BASELINE_PRIOR = 120.0;
    private static final double WIN_SCORE = 100_000.0;
    private static final int[] DR = { -1, -1, 0, 1, 1, 1, 0, -1 };
    private static final int[] DC = { 0, 1, 1, 1, 0, -1, -1, -1 };

    private CompetitiveStrategy() {
    }

    /** Per-match belief over opponent locations when fog hides the opponent. */
    public static final class Memory {
        private double[] opponentBelief;
        private int lastBeliefTurn;

        public Memory(int size) {
            opponentBelief = new double[size * size];
        }
    }

    public static String chooseMove(TurnState state, Memory memory) {
        if (state == null || state.board == null || state.pos == null) {
            return null;
        }
        List<String> legal = state.board.legalMoves(state.pos, state.opp);
        if (legal.isEmpty()) {
            return null;
        }

        updateBelief(state, memory);
        String baselinePreferred = ArenaEvaluator.chooseMove(state);
        if (validPosition(state.opp, state.board.size)) {
            Search search = new Search(state, NODE_LIMIT, baselinePreferred);
            return search.choose(legal, SEARCH_DEPTH);
        }
        return chooseWithHiddenOpponent(state, legal, memory, baselinePreferred);
    }

    private static String chooseWithHiddenOpponent(
        TurnState state,
        List<String> legal,
        Memory memory,
        String baselinePreferred
    ) {
        BoardState board = state.board;
        int size = board.size;
        double[] currentBelief = memory.opponentBelief;
        double[] nextBelief = propagate(state, currentBelief);
        String bestDirection = legal.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;

        for (String direction : legal) {
            int[] landing = BoardState.simulateMove(state.pos, direction);
            int cell = landing[0] * size + landing[1];
            double score = soloPotential(state, landing, state.pos);
            if (direction.equals(baselinePreferred)) {
                score += BASELINE_PRIOR;
            }
            // Penalize a move into a plausible hidden position or one the opponent
            // could choose simultaneously. Collision is usually at least a draw.
            score -= 18_000.0 * currentBelief[cell];
            score -= 2_500.0 * nextBelief[cell];

            double adjacentThreat = 0.0;
            for (int oppCell = 0; oppCell < currentBelief.length; oppCell++) {
                double probability = currentBelief[oppCell];
                if (probability <= 0.0) {
                    continue;
                }
                int row = oppCell / size;
                int col = oppCell % size;
                if (Math.abs(row - landing[0]) <= 1 && Math.abs(col - landing[1]) <= 1
                    && (row != landing[0] || col != landing[1])) {
                    adjacentThreat += probability;
                }
            }
            score -= 120.0 * Math.min(1.0, adjacentThreat);
            if (state.pickup && landing[0] == size / 2 && landing[1] == size / 2) {
                score += 35.0;
            }
            if (score > bestScore) {
                bestScore = score;
                bestDirection = direction;
            }
        }
        return bestDirection;
    }

    private static double soloPotential(TurnState state, int[] landing, int[] oldPosition) {
        BoardState board = state.board;
        int size = board.size;
        boolean[] blocked = flattenBlocked(board);
        blocked[oldPosition[0] * size + oldPosition[1]] = true;
        return maxComponentAfterLeaving(board, blocked, landing[0] * size + landing[1], -1) * 24.0
            + legalDestinations(board, blocked, landing[0] * size + landing[1], -1).length * 12.0;
    }

    private static void updateBelief(TurnState state, Memory memory) {
        if (memory == null || memory.opponentBelief.length != state.board.size * state.board.size) {
            return;
        }
        int size = state.board.size;
        if (validPosition(state.opp, size)) {
            Arrays.fill(memory.opponentBelief, 0.0);
            memory.opponentBelief[state.opp[0] * size + state.opp[1]] = 1.0;
            memory.lastBeliefTurn = state.t;
            return;
        }

        double total = sum(memory.opponentBelief);
        if (total <= 0.0) {
            int[] lastKnown = state.board.getLastKnownOpp();
            if (validPosition(lastKnown, size)) {
                memory.opponentBelief[lastKnown[0] * size + lastKnown[1]] = 1.0;
                total = 1.0;
                memory.lastBeliefTurn = Math.max(0, state.t - 1);
            }
        }
        if (total <= 0.0) {
            return;
        }

        int elapsed = Math.min(8, Math.max(0, state.t - memory.lastBeliefTurn));
        for (int i = 0; i < elapsed; i++) {
            memory.opponentBelief = propagate(state, memory.opponentBelief);
        }
        memory.lastBeliefTurn = state.t;
    }

    private static double[] propagate(TurnState state, double[] distribution) {
        int size = state.board.size;
        double[] next = new double[distribution.length];
        for (int cell = 0; cell < distribution.length; cell++) {
            double probability = distribution[cell];
            if (probability <= 0.0) {
                continue;
            }
            int row = cell / size;
            int col = cell % size;
            double weightTotal = 0.0;
            for (int i = 0; i < 8; i++) {
                int nr = row + DR[i];
                int nc = col + DC[i];
                if (!state.board.inBounds(nr, nc)
                    || state.board.isBlocked(nr, nc)
                    || samePosition(nr, nc, state.pos)) {
                    continue;
                }
                int exits = 0;
                for (int j = 0; j < 8; j++) {
                    int ar = nr + DR[j];
                    int ac = nc + DC[j];
                    if (state.board.inBounds(ar, ac)
                        && !state.board.isBlocked(ar, ac)
                        && !samePosition(ar, ac, state.pos)) {
                        exits++;
                    }
                }
                double weight = 0.5 + exits;
                weightTotal += weight;
            }
            if (weightTotal > 0.0) {
                normalizeContributions(state, row, col, probability, weightTotal, next);
            } else {
                next[cell] += probability;
            }
        }
        normalize(next);
        return next;
    }

    private static void normalizeContributions(
        TurnState state,
        int row,
        int col,
        double probability,
        double weightTotal,
        double[] next
    ) {
        int size = state.board.size;
        for (int i = 0; i < 8; i++) {
            int nr = row + DR[i];
            int nc = col + DC[i];
            if (!state.board.inBounds(nr, nc)
                || state.board.isBlocked(nr, nc)
                || samePosition(nr, nc, state.pos)) {
                continue;
            }
            int exits = 0;
            for (int j = 0; j < 8; j++) {
                int ar = nr + DR[j];
                int ac = nc + DC[j];
                if (state.board.inBounds(ar, ac)
                    && !state.board.isBlocked(ar, ac)
                    && !samePosition(ar, ac, state.pos)) {
                    exits++;
                }
            }
            double weight = 0.5 + exits;
            int destination = nr * size + nc;
            next[destination] += probability * weight / weightTotal;
        }
    }

    private static void normalize(double[] values) {
        double sum = sum(values);
        if (sum > 0.0) {
            for (int i = 0; i < values.length; i++) {
                values[i] /= sum;
            }
        }
    }

    private static double sum(double[] values) {
        double total = 0.0;
        for (double value : values) {
            total += value;
        }
        return total;
    }

    private static boolean validPosition(int[] position, int size) {
        return position != null && position.length >= 2
            && position[0] >= 0 && position[1] >= 0
            && position[0] < size && position[1] < size;
    }

    private static boolean samePosition(int row, int col, int[] position) {
        return position != null && position.length >= 2
            && row == position[0] && col == position[1];
    }

    private static boolean[] flattenBlocked(BoardState board) {
        int size = board.size;
        boolean[] blocked = new boolean[size * size];
        for (int row = 0; row < size; row++) {
            for (int col = 0; col < size; col++) {
                blocked[row * size + col] = board.isBlocked(row, col);
            }
        }
        return blocked;
    }

    private static int[] legalDestinations(BoardState board, boolean[] blocked, int position, int opponent) {
        int size = board.size;
        int row = position / size;
        int col = position % size;
        int[] destinations = new int[8];
        int count = 0;
        for (int i = 0; i < 8; i++) {
            int nr = row + DR[i];
            int nc = col + DC[i];
            if (!board.inBounds(nr, nc)) {
                continue;
            }
            int cell = nr * size + nc;
            if (!blocked[cell] && cell != opponent) {
                destinations[count++] = cell;
            }
        }
        return Arrays.copyOf(destinations, count);
    }

    private static double maxComponentAfterLeaving(
        BoardState board,
        boolean[] blocked,
        int position,
        int opponent
    ) {
        int size = board.size;
        boolean[] unavailable = blocked.clone();
        unavailable[position] = true;
        if (opponent >= 0) {
            unavailable[opponent] = true;
        }
        int[] starts = legalDestinations(board, unavailable, position, opponent);
        boolean[] visited = new boolean[unavailable.length];
        int best = 0;
        for (int start : starts) {
            if (visited[start]) {
                continue;
            }
            int area = flood(board, unavailable, start, visited);
            best = Math.max(best, area);
        }
        return best;
    }

    private static int flood(BoardState board, boolean[] blocked, int start, boolean[] visited) {
        int size = board.size;
        int[] queue = new int[blocked.length];
        int head = 0;
        int tail = 0;
        queue[tail++] = start;
        visited[start] = true;
        int weightedArea = 0;
        while (head < tail) {
            int cell = queue[head++];
            int row = cell / size;
            int col = cell % size;
            weightedArea += board.isSeen(row, col) ? 4 : 3;
            for (int i = 0; i < 8; i++) {
                int nr = row + DR[i];
                int nc = col + DC[i];
                if (!board.inBounds(nr, nc)) {
                    continue;
                }
                int next = nr * size + nc;
                if (!blocked[next] && !visited[next]) {
                    visited[next] = true;
                    queue[tail++] = next;
                }
            }
        }
        return weightedArea;
    }

    private static final class Search {
        private final BoardState board;
        private final int size;
        private final int[] neighbors;
        private final int rootMine;
        private final int rootOpponent;
        private final boolean pickup;
        private final String baselinePreferred;
        private int visitedNodes;
        private final int nodeLimit;

        private Search(TurnState state, int nodeLimit, String baselinePreferred) {
            board = state.board;
            size = board.size;
            rootMine = state.pos[0] * size + state.pos[1];
            rootOpponent = state.opp[0] * size + state.opp[1];
            pickup = state.pickup;
            this.baselinePreferred = baselinePreferred;
            neighbors = new int[size * size * 8];
            Arrays.fill(neighbors, -1);
            for (int cell = 0; cell < size * size; cell++) {
                int row = cell / size;
                int col = cell % size;
                for (int i = 0; i < 8; i++) {
                    int nr = row + DR[i];
                    int nc = col + DC[i];
                    if (board.inBounds(nr, nc)) {
                        neighbors[cell * 8 + i] = nr * size + nc;
                    }
                }
            }
            this.nodeLimit = nodeLimit;
        }

        private String choose(List<String> legal, int depth) {
            boolean[] blocked = flattenBlocked(board);
            return chooseFrom(rootMine, rootOpponent, legal, depth, blocked);
        }

        private String chooseFrom(
            int myPosition,
            int opponent,
            List<String> legal,
            int depth,
            boolean[] blocked
        ) {
            String bestDirection = legal.get(0);
            double bestValue = Double.NEGATIVE_INFINITY;
            double alpha = Double.NEGATIVE_INFINITY;
            for (String direction : legal) {
                int index = BoardState.DIRECTIONS.indexOf(direction);
                int destination = neighbors[myPosition * 8 + index];
                double rootBonus = (pickup && destination / size == size / 2
                    && destination % size == size / 2 ? 35.0 : 0.0)
                    + (direction.equals(baselinePreferred) ? BASELINE_PRIOR : 0.0);
                double worst = Double.POSITIVE_INFINITY;
                int[] enemyMoves = opponent >= 0
                    ? destinations(opponent, myPosition, blocked)
                    : new int[] { -1 };
                if (enemyMoves.length == 0) {
                    return direction;
                }
                for (int enemyDestination : enemyMoves) {
                    double value;
                    if (destination == enemyDestination) {
                        value = 0.0; // simultaneous collision is treated as a draw
                    } else {
                        boolean[] nextBlocked = blocked.clone();
                        nextBlocked[myPosition] = true;
                        if (opponent >= 0) {
                            nextBlocked[opponent] = true;
                        }
                        value = search(
                            destination,
                            enemyDestination,
                            nextBlocked,
                            depth - 1,
                            alpha - rootBonus,
                            worst
                        );
                    }
                    worst = Math.min(worst, value);
                    if (worst + rootBonus <= alpha) {
                        break;
                    }
                }
                double candidateValue = worst + rootBonus;
                if (candidateValue > bestValue) {
                    bestValue = candidateValue;
                    bestDirection = direction;
                }
                alpha = Math.max(alpha, bestValue);
            }
            return bestDirection;
        }

        private double search(
            int mine,
            int opponent,
            boolean[] blocked,
            int depth,
            double alpha,
            double beta
        ) {
            if (++visitedNodes > nodeLimit) {
                return evaluate(mine, opponent, blocked);
            }
            int[] myMoves = destinations(mine, opponent, blocked);
            int[] enemyMoves = destinations(opponent, mine, blocked);
            if (myMoves.length == 0 || enemyMoves.length == 0) {
                if (myMoves.length == 0 && enemyMoves.length == 0) {
                    return 0.0;
                }
                return myMoves.length == 0 ? -WIN_SCORE : WIN_SCORE;
            }
            if (depth <= 0) {
                return evaluate(mine, opponent, blocked);
            }

            double best = Double.NEGATIVE_INFINITY;
            for (int myNext : myMoves) {
                double worst = Double.POSITIVE_INFINITY;
                for (int enemyNext : enemyMoves) {
                    double value;
                    if (myNext == enemyNext) {
                        value = 0.0;
                    } else {
                        boolean[] nextBlocked = blocked.clone();
                        nextBlocked[mine] = true;
                        nextBlocked[opponent] = true;
                        value = search(myNext, enemyNext, nextBlocked, depth - 1, alpha, worst);
                    }
                    worst = Math.min(worst, value);
                    if (worst <= alpha) {
                        break;
                    }
                }
                best = Math.max(best, worst);
                alpha = Math.max(alpha, best);
                if (alpha >= beta) {
                    break;
                }
            }
            return best;
        }

        private int[] destinations(int position, int opponent, boolean[] blocked) {
            int[] result = new int[8];
            int count = 0;
            for (int i = 0; i < 8; i++) {
                int cell = neighbors[position * 8 + i];
                if (cell >= 0 && !blocked[cell] && cell != opponent) {
                    result[count++] = cell;
                }
            }
            return Arrays.copyOf(result, count);
        }

        private double evaluate(int mine, int opponent, boolean[] blocked) {
            if (opponent < 0) {
                return maxComponentAfterLeaving(board, blocked, mine, -1) * 20.0
                    + destinations(mine, -1, blocked).length * 15.0;
            }
            int myMoves = destinations(mine, opponent, blocked).length;
            int enemyMoves = destinations(opponent, mine, blocked).length;
            if (myMoves == 0 || enemyMoves == 0) {
                if (myMoves == 0 && enemyMoves == 0) {
                    return 0.0;
                }
                return myMoves == 0 ? -WIN_SCORE : WIN_SCORE;
            }

            double myCapacity = maxComponentAfterLeaving(board, blocked, mine, opponent);
            double enemyCapacity = maxComponentAfterLeaving(board, blocked, opponent, mine);
            int[][] myDistances = distances(mine, opponent, blocked);
            int[][] enemyDistances = distances(opponent, mine, blocked);
            double territory = 0.0;
            for (int cell = 0; cell < size * size; cell++) {
                if (blocked[cell]) {
                    continue;
                }
                int row = cell / size;
                int col = cell % size;
                int mineDistance = myDistances[row][col];
                int enemyDistance = enemyDistances[row][col];
                double cellWeight = board.isSeen(row, col) ? 1.0 : 0.72;
                if (mineDistance >= 0 && (enemyDistance < 0 || mineDistance < enemyDistance)) {
                    territory += cellWeight;
                } else if (enemyDistance >= 0 && (mineDistance < 0 || enemyDistance < mineDistance)) {
                    territory -= cellWeight;
                }
            }
            return (myCapacity - enemyCapacity) * 18.0
                + territory * 8.0
                + myMoves * 24.0
                - enemyMoves * 18.0;
        }

        private int[][] distances(int start, int other, boolean[] blocked) {
            int[][] distance = new int[size][size];
            for (int[] row : distance) {
                Arrays.fill(row, -1);
            }
            boolean[] visited = blocked.clone();
            visited[other] = true;
            visited[start] = false;
            int[] queue = new int[size * size];
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            visited[start] = true;
            distance[start / size][start % size] = 0;
            while (head < tail) {
                int cell = queue[head++];
                int row = cell / size;
                int col = cell % size;
                for (int i = 0; i < 8; i++) {
                    int next = neighbors[cell * 8 + i];
                    if (next < 0 || visited[next]) {
                        continue;
                    }
                    visited[next] = true;
                    distance[next / size][next % size] = distance[row][col] + 1;
                    queue[tail++] = next;
                }
            }
            return distance;
        }
    }
}
