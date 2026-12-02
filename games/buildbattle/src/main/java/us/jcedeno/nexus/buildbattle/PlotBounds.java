package us.jcedeno.nexus.buildbattle;

import org.bukkit.Location;
import org.bukkit.block.Block;

/** Half-open interior bounds shared by movement, edits, and procedural generation. */
record PlotBounds(int minX, int minZ, int size, int floorY, int height) {
    record Cell(int x, int y, int z) {
        static Cell of(Block block) { return new Cell(block.getX(), block.getY(), block.getZ()); }
    }

    int endX() { return minX + size; }
    int endZ() { return minZ + size; }
    int topY() { return floorY + height; }

    boolean inside(double x, double z) {
        return x >= minX && x < endX() && z >= minZ && z < endZ();
    }

    boolean edit(Cell cell) {
        return inside(cell.x, cell.z) && cell.y > floorY && cell.y <= topY();
    }

    boolean view(Location at, boolean builder) {
        double ceiling = builder ? topY() + 1.0 : topY() + 8.0;
        return inside(at.getX(), at.getZ()) && at.getY() >= floorY + 1 && at.getY() <= ceiling;
    }
}
