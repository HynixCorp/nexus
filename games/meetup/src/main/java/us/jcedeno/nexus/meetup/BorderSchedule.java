package us.jcedeno.nexus.meetup;

/** Radius in blocks follows a hold, a linear shrink, and a fixed-size finale. */
record BorderSchedule(int startRadius, int finalRadius, int holdSeconds, int shrinkSeconds) {
    BorderSchedule {
        if (finalRadius < 1 || startRadius <= finalRadius || holdSeconds < 0 || shrinkSeconds < 1) {
            throw new IllegalArgumentException("Invalid border schedule");
        }
    }

    long startsAt() { return holdSeconds * 20L; }
    long endsAt() { return startsAt() + shrinkSeconds * 20L; }

    double radiusAt(long tick) {
        double progress = Math.clamp((tick - startsAt()) / (shrinkSeconds * 20.0), 0, 1);
        return Math.fma(finalRadius - startRadius, progress, startRadius);
    }
}
