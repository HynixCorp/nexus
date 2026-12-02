package us.jcedeno.nexus.murdermystery;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

enum Mode {
    CLASSIC("classic", 3), DOUBLE_UP("double-up", 5), INFECTION("infection", 3), ASSASSINS("assassins", 2);

    final String id;
    final int minimum;

    Mode(String id, int minimum) {
        this.id = id;
        this.minimum = minimum;
    }

    boolean mystery() {
        return this == CLASSIC || this == DOUBLE_UP;
    }

    static Mode parse(String value) {
        return Arrays.stream(values()).filter(mode -> mode.id.equals(value.toLowerCase(Locale.ROOT)))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Unsupported Murder Mystery mode: " + value));
    }

    static List<String> ids() {
        return Arrays.stream(values()).map(mode -> mode.id).toList();
    }
}
