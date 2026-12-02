package us.jcedeno.nexus.bots.fixture;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.permission.Tristate;
import com.velocitypowered.api.proxy.Player;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Test-only Velocity plugin for the local moderation fixture. It stands in for a permission plugin that grants
 * staff commands without a network role: the players named in {@code E2E_STAFF_PLAYERS} (comma-separated
 * usernames) receive every {@code nexus.moderation.*} permission, so Velocity runs their staff commands and the
 * control plane must refuse them for lacking a staff role. Real staff get their permissions from their profile
 * roles through NexusProxy. Other permissions keep the previously installed function's decisions.
 *
 * <p>{@code tools/bots/local.py} compiles this file against the Velocity server jar and stages it next to
 * NexusProxy. It is never part of a production build.
 */
public final class E2EPermissions {
    private static final String PREFIX = "nexus.moderation.";
    private final Set<String> staff = Arrays.stream(System.getenv().getOrDefault("E2E_STAFF_PLAYERS", "").split(","))
            .map(String::strip).filter(name -> !name.isEmpty()).collect(Collectors.toUnmodifiableSet());

    /** Grants the moderation permissions to configured staff players as they log in. */
    @Subscribe
    public void onPermissionsSetup(PermissionsSetupEvent event) {
        if (!(event.getSubject() instanceof Player player) || !staff.contains(player.getUsername())) return;
        PermissionFunction defaults = event.getProvider().createFunction(event.getSubject());
        event.setProvider(subject -> permission ->
                permission.startsWith(PREFIX) ? Tristate.TRUE : defaults.getPermissionValue(permission));
    }
}
