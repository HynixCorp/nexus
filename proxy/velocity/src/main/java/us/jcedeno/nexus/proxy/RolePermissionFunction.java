package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.permission.Tristate;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Answers TRUE for the nodes in a player's network role bundle and defers every other node to the function that
 * was installed before Nexus, such as LuckPerms or Velocity's default. Roles only add permissions: a node outside
 * the bundle keeps whatever the previous function decides, including an explicit FALSE.
 *
 * @param bundle the player's current role permission nodes, read on every check so role changes apply at once
 * @param fallback the previously installed permission function
 */
record RolePermissionFunction(Supplier<Set<String>> bundle, PermissionFunction fallback) implements PermissionFunction {
    RolePermissionFunction {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public Tristate getPermissionValue(String permission) {
        return bundle.get().contains(permission) ? Tristate.TRUE : fallback.getPermissionValue(permission);
    }
}
