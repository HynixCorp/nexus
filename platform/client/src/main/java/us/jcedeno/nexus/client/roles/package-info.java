/**
 * Network roles shared by the Velocity proxy and Paper servers.
 *
 * <ul>
 *   <li>{@code RoleCatalog} – the canonical role catalog resource ({@code nexus/roles.json}) with display prefixes,
 *       staff ranks, grant rules and inherited permission bundles, plus a server's optional override file.</li>
 *   <li>{@code PlayerRoleDirectory} – the roles of tracked online players, read from the control plane's
 *       {@code GetPlayerRoles} and refreshed on {@code nexus.player.roles} events, with stale replies discarded.</li>
 * </ul>
 */
package us.jcedeno.nexus.client.roles;
