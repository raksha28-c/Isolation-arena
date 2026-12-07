import client.BoardState;
import client.TurnState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Legal one-turn opponent movement estimates using only currently visible information.
 */
public final class OpponentModel {

    private OpponentModel() {
    }

    /**
     * Estimates the opponent's legal next moves. If the opponent is outside current
     * vision, {@link MoveEstimate#positionKnown} is false and no stale position is assumed.
     */
    public static MoveEstimate estimateMoves(TurnState state) {
        if (state == null || state.board == null || !isPosition(state.opp, state.board.size)
            || (state.pos != null && !isPosition(state.pos, state.board.size))) {
            return new MoveEstimate(false, null, List.of(), List.of());
        }

        List<String> directions = state.board.legalMoves(state.opp, state.pos);
        List<int[]> destinations = new ArrayList<>(directions.size());
        for (String direction : directions) {
            destinations.add(BoardState.simulateMove(state.opp, direction));
        }
        return new MoveEstimate(true, state.opp, directions, destinations);
    }

    private static boolean isPosition(int[] position, int boardSize) {
        return position != null
            && position.length >= 2
            && position[0] >= 0
            && position[1] >= 0
            && position[0] < boardSize
            && position[1] < boardSize;
    }

    /**
     * Immutable snapshot of the opponent's known location and legal next steps.
     */
    public static final class MoveEstimate {
        public final boolean positionKnown;
        private final int[] position;
        private final List<String> directions;
        private final List<int[]> destinations;

        private MoveEstimate(
            boolean positionKnown,
            int[] position,
            List<String> directions,
            List<int[]> destinations
        ) {
            this.positionKnown = positionKnown;
            this.position = position != null ? position.clone() : null;
            this.directions = Collections.unmodifiableList(new ArrayList<>(directions));
            List<int[]> copiedDestinations = new ArrayList<>(destinations.size());
            for (int[] destination : destinations) {
                copiedDestinations.add(destination.clone());
            }
            this.destinations = Collections.unmodifiableList(copiedDestinations);
        }

        public int[] position() {
            return position != null ? position.clone() : null;
        }

        public List<String> directions() {
            return directions;
        }

        public List<int[]> destinations() {
            List<int[]> copy = new ArrayList<>(destinations.size());
            for (int[] destination : destinations) {
                copy.add(destination.clone());
            }
            return Collections.unmodifiableList(copy);
        }
    }
}