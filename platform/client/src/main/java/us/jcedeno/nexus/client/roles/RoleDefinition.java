package us.jcedeno.nexus.client.roles;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One network role after inheritance and any server override are applied.
 *
 * @param id exact, lower-case name stored on player profiles
 * @param name display name
 * @param rank staff rank, {@code 0} for roles without moderation authority
 * @param prefix MiniMessage prefix shown before the player's name in chat and the tab list, possibly blank
 * @param inherits roles whose permission bundles this role includes
 * @param grants roles a holder may grant or remove. The control plane enforces this list.
 * @param permissions effective permission nodes, including inherited ones
 */
public record RoleDefinition(String id, String name, int rank, String prefix, List<String> inherits,
                             List<String> grants, Set<String> permissions) {
    /** Copies the collections so the definition stays immutable. */
    public RoleDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        prefix = prefix == null ? "" : prefix;
        inherits = List.copyOf(inherits);
        grants = List.copyOf(grants);
        permissions = Set.copyOf(permissions);
    }

    /** Whether the role carries moderation authority. */
    public boolean staff() {
        return rank > 0;
    }
}
