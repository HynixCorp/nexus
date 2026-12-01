package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.List;

/** Arithmetic shared by drop scaling, mining quotas and time windows. */
final class Harvest {
    private Harvest() {}

    static List<Integer> stacks(int amount, int multiplier, int maxStack) {
        if (amount < 0 || multiplier < 1 || maxStack < 1) throw new IllegalArgumentException();
        List<Integer> sizes = new ArrayList<>();
        for (int left = Math.multiplyExact(amount, multiplier); left > 0; left -= Math.min(left, maxStack)) {
            sizes.add(Math.min(left, maxStack));
        }
        return sizes;
    }

    static int allowed(int used, int cap, int requested) {
        return Math.min(requested, Math.max(0, cap - used));
    }

    static long remaining(long deadline, long now) {
        return Math.max(0L, deadline - now);
    }
}
