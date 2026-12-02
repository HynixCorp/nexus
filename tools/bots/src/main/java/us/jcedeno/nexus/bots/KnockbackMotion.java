package us.jcedeno.nexus.bots;

import org.cloudburstmc.math.vector.Vector3d;

/** Minimal airborne integration for a fixture that stages a clear trajectory over the void. */
final class KnockbackMotion {
    private Vector3d impulse;
    private boolean following;

    void receive(Vector3d velocity) {
        if (velocity.lengthSquared() > 0) impulse = velocity;
    }

    boolean follow() {
        if (impulse == null) return false;
        following = true;
        return true;
    }

    Vector3d step() {
        if (!following) return Vector3d.ZERO;
        var delta = impulse;
        impulse = impulse.sub(0, .08, 0).mul(.91, .98, .91);
        return delta;
    }

    void reset() {
        impulse = null;
        following = false;
    }
}
