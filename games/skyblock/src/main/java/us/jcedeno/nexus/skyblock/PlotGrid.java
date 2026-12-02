package us.jcedeno.nexus.skyblock;

/** Chunk-aligned, bounded allocation with the first cell reserved for the realm lobby. */
record PlotGrid(int spacing, int columns, int surface) {
    PlotGrid {
        if (spacing < 128 || spacing > 512 || spacing % 32 != 0 || columns < 2 || columns > 512
            || surface < 16 || surface > 240) {
            throw new IllegalArgumentException("Invalid SkyBlock grid geometry");
        }
    }

    record Point(int x, int y, int z) {}

    int capacity() {
        return columns * columns;
    }

    Point center(int slot) {
        if (slot < 0 || slot >= capacity()) {
            throw new IllegalArgumentException("Invalid SkyBlock plot slot: " + slot);
        }
        return new Point(slot % columns * spacing + 8, surface, slot / columns * spacing + 8);
    }

    int slotAt(int x, int z) {
        int column = Math.floorDiv(x - 8 + spacing / 2, spacing);
        int row = Math.floorDiv(z - 8 + spacing / 2, spacing);
        if (column < 0 || column >= columns || row < 0 || row >= columns) {
            return -1;
        }
        return row * columns + column;
    }

    Point trial(int slot) {
        Point center = center(slot);
        return new Point(center.x() + spacing / 2 - 16, center.y() + 1, center.z());
    }

    boolean contains(int slot, int radius, int x, int z) {
        Point center = center(slot);
        return Math.abs(x - center.x()) <= radius && Math.abs(z - center.z()) <= radius;
    }
}
