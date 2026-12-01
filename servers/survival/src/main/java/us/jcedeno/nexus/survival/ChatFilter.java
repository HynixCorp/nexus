package us.jcedeno.nexus.survival;

import java.util.UUID;
import net.kyori.adventure.text.Component;

/** Optional ServicesManager provider. Paper may call this method concurrently on async chat threads. */
@FunctionalInterface
public interface ChatFilter {
    /** Returns true when the signed player's message may be delivered. */
    boolean allows(UUID sender, Component message);
}
