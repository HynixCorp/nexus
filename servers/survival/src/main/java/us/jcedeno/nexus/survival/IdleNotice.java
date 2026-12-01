package us.jcedeno.nexus.survival;

import java.util.UUID;

/** The operator starts its idle clock only once the world is empty. Notify each last player once. */
final class IdleNotice {
    private UUID lastWarned;

    boolean shouldWarn(UUID solePlayer, int timeoutSeconds) {
        if (solePlayer == null || timeoutSeconds <= 0) {
            lastWarned = null;
            return false;
        }
        if (solePlayer.equals(lastWarned)) return false;
        lastWarned = solePlayer;
        return true;
    }
}
