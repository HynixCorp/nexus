package us.jcedeno.nexus.arcade;

import java.util.Arrays;
import java.util.List;
import org.bukkit.util.BoundingBox;

/** A movable cut-out mask. Shapes are stored bottom row first. */
record WallShape(List<String> rows, int offset) {
    static final int HEIGHT = 3;

    static List<String> parse(String value, int runwayWidth) {
        var rows = Arrays.asList(value.split("/", -1));
        int width = rows.getFirst().length();
        if (rows.size() != HEIGHT || width < 1 || width > runwayWidth
            || rows.stream().anyMatch(row -> row.length() != width || !row.matches("[.#]+"))) {
            throw new IllegalArgumentException("Invalid Hole in the Wall shape " + value);
        }
        var shape = new WallShape(rows, 0);
        for (int x = 0; x < width; x++) {
            if (shape.open(x, 0) && shape.open(x, 1)) {
                return List.copyOf(rows);
            }
        }
        throw new IllegalArgumentException("A wall needs a two-block-high opening");
    }

    boolean open(int x, int y) {
        int column = x - offset;
        return y >= 0 && y < HEIGHT && column >= 0 && column < rows.getFirst().length()
            && rows.get(y).charAt(column) == '.';
    }

    boolean fits(BoundingBox player, int floorY, int halfWidth) {
        int left = (int) Math.floor(player.getMinX() + 1e-6);
        int right = (int) Math.floor(player.getMaxX() - 1e-6);
        int bottom = (int) Math.floor(player.getMinY() - floorY - 1 + 1e-6);
        int top = (int) Math.floor(player.getMaxY() - floorY - 1 - 1e-6);
        if (left < -halfWidth || right > halfWidth || bottom < 0 || top >= HEIGHT) {
            return false;
        }
        for (int x = left; x <= right; x++) {
            for (int y = bottom; y <= top; y++) {
                if (!open(x, y)) {
                    return false;
                }
            }
        }
        return true;
    }
}
