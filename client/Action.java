package client;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Represents an agent action for a single turn: either a move or placing a bomb.
 */
public final class Action {

    private static final Set<String> VALID_DIRECTIONS = Set.of(
        "N", "NE", "E", "SE", "S", "SW", "W", "NW"
    );

    public final String type;
    public final String direction;
    public final int countdown;

    private Action(String type, String direction, int countdown) {
        this.type = type;
        this.direction = direction;
        this.countdown = countdown;
    }

    /**
     * Move one tile in the given compass direction.
     *
     * <p>Valid directions are {@code "N"}, {@code "NE"}, {@code "E"}, {@code "SE"},
     * {@code "S"}, {@code "SW"}, {@code "W"}, and {@code "NW"}.
     *
     * <p>Moving leaves a permanent trail on your previous tile and cannot enter
     * obstacles, existing trails, the opponent's tile, or go out of bounds
     * (9x9 grid, {@code 0..8}). Stepping onto {@code [4, 4]} picks up the bomb
     * if it is currently available.
     *
     * @param direction compass direction to move
     * @return an {@link Action} representing the move
     */
    public static Action move(String direction) {
        if (direction == null || !VALID_DIRECTIONS.contains(direction)) {
            throw new IllegalArgumentException("Invalid move direction: " + direction);
        }
        return new Action("MOVE", direction, 0);
    }

    /**
     * Place a bomb on your current tile with a fuse of {@code 2}, {@code 3},
     * {@code 4}, or {@code 5} turns.
     *
     * <p>Placing a bomb consumes your turn (you stay on your current tile and do
     * not leave a trail). Requires {@code state.hasBomb} to be {@code true}.
     * When the countdown reaches {@code 0}, the bomb detonates in a 3x3 blast
     * centered on its tile, destroying trails (fixed obstacles are indestructible), and any agent caught
     * inside (hitting both agents results in a draw).
     *
     * @param countdown turns until detonation ({@code 2..5})
     * @return an {@link Action} representing bomb placement
     */
    public static Action placeBomb(int countdown) {
        if (countdown < 2 || countdown > 5) {
            throw new IllegalArgumentException("Bomb countdown must be 2, 3, 4, or 5, got: " + countdown);
        }
        return new Action("BOMB", null, countdown);
    }

    public Map<String, Object> toProtocolMap(int turn) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("op", "act");
        msg.put("t", turn);
        if ("MOVE".equals(type)) {
            msg.put("move", direction);
        } else {
            msg.put("act", "BOMB");
            msg.put("cd", countdown);
        }
        return msg;
    }

    @Override
    public String toString() {
        return "MOVE".equals(type) ? "Action.move(" + direction + ")" : "Action.placeBomb(" + countdown + ")";
    }
}
