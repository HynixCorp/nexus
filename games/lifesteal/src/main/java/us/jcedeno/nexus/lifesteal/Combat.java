package us.jcedeno.nexus.lifesteal;

import io.papermc.paper.datacomponent.item.ResolvableProfile;
import java.net.InetAddress;
import java.util.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerQuitEvent;
import us.jcedeno.nexus.core.NexusApi;

final class Combat implements Listener {
    private final LifestealPlugin game;
    private final long newbie, cooldown, tagTime;
    private final double maceCap;
    private final int windTicks, radius;
    private final boolean sameAddress;
    private final List<Set<UUID>> linked = new ArrayList<>();
    private final Map<UUID, Long> tags = new HashMap<>();
    private final Map<UUID, Body> bodies = new HashMap<>();
    private final Map<UUID, UUID> owners = new HashMap<>();
    private final Map<Chunk, Integer> tickets = new HashMap<>();
    record Body(Mannequin npc, InetAddress address, long expires, Chunk chunk) {}

    Combat(LifestealPlugin game) {
        this.game = game;
        newbie = seconds("protection.newbie-seconds");
        cooldown = seconds("protection.pair-seconds");
        tagTime = seconds("protection.combat-seconds");
        radius = game.number("protection.spawn-radius", 0, 10000);
        windTicks = game.number("balance.wind-cooldown-ticks", 0, 72000);
        maceCap = game.getConfig().getDouble("balance.mace-damage-cap");
        sameAddress = game.getConfig().getBoolean("protection.same-address");
        for (String row : game.getConfig().getStringList("protection.linked-accounts")) {
            var group = new HashSet<UUID>();
            for (String id : row.split(",")) group.add(UUID.fromString(id.strip()));
            linked.add(group);
        }
    }
    private long seconds(String key) { return game.number(key, 0, 31536000) * 1000L; }
    boolean spawn(Location at) {
        if (radius == 0 || !game.world().equals(at.getWorld())) return false;
        var spawn = game.world().getSpawnLocation();
        return Math.hypot(at.getX()-spawn.getX(), at.getZ()-spawn.getZ()) <= radius;
    }
    private boolean protectedPlayer(UUID id, Location at) {
        var m = game.season.members.get(id);
        return m == null || m.hearts == 0 || game.now() - m.joined < newbie || spawn(at);
    }
    private static InetAddress address(Player p) {
        return p.getAddress() == null ? null : p.getAddress().getAddress();
    }
    private boolean alt(UUID victim, Player killer, InetAddress address) {
        if (killer == null) return false;
        return (sameAddress && address != null && address.equals(address(killer))) ||
            linked.stream().anyMatch(group -> group.contains(victim) && group.contains(killer.getUniqueId()));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        Player attacker = e.getDamageSource().getCausingEntity() instanceof Player p ? p : null;
        UUID victim = e.getEntity() instanceof Player p ? p.getUniqueId() : owners.get(e.getEntity().getUniqueId());
        if (victim == null) return;
        if (spawn(e.getEntity().getLocation())) { e.setCancelled(true); return; }
        if (attacker == null || victim.equals(attacker.getUniqueId())) return;
        if (!game.playing(attacker) || protectedPlayer(victim, e.getEntity().getLocation()) ||
                protectedPlayer(attacker.getUniqueId(), attacker.getLocation())) {
            e.setCancelled(true);
            game.tell(attacker, "protected");
            return;
        }
        if (maceCap > 0 && e.getDamageSource().getDirectEntity() == attacker &&
            attacker.getInventory().getItemInMainHand().getType() == Material.MACE && e.getDamage() > maceCap)
            e.setDamage(maceCap);
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void tag(EntityDamageEvent e) {
        if (e.getFinalDamage() <= 0 || !(e.getDamageSource().getCausingEntity() instanceof Player attacker)) return;
        UUID victim = e.getEntity() instanceof Player p ? p.getUniqueId() : owners.get(e.getEntity().getUniqueId());
        if (victim == null || victim.equals(attacker.getUniqueId())) return;
        long until = game.now() + tagTime;
        tags.put(attacker.getUniqueId(), until);
        tags.put(victim, until);
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void wind(ProjectileLaunchEvent e) {
        if (windTicks > 0 && e.getEntity() instanceof WindCharge wind && wind.getShooter() instanceof Player p)
            game.getServer().getScheduler().runTask(game, () -> p.setCooldown(Material.WIND_CHARGE, windTicks));
    }
    @EventHandler(ignoreCancelled = true)
    public void death(EntityDeathEvent e) {
        var entity = e.getEntity();
        Player online = entity instanceof Player p ? p : null;
        UUID id = online == null ? owners.get(entity.getUniqueId()) : online.getUniqueId();
        if (id == null) return;
        tags.remove(id);
        var killer = entity.getKiller();
        InetAddress address = online == null ? bodies.get(id).address : address(online);
        if (online == null) {
            e.getDrops().clear();
            e.setDroppedExp(0);
            remove(id, false);
        }
        if (!game.live() || game.season.members.get(id).hearts == 0) return;
        if (killer != null && (!game.playing(killer) || killer.getUniqueId().equals(id))) killer = null;
        var result = game.season.death(id, killer == null ? null : killer.getUniqueId(), alt(id, killer, address),
            game.now(), cooldown, game.cap, game.natural);
        if (online == null) game.season.members.get(id).needsSpawn = true;
        game.save();
        var at = entity.getLocation();
        var hooks = NexusApi.get().cosmetics();
        if (online != null) {
            hooks.death(online, at);
            game.tell(online, "loss", LifestealPlugin.arg("n", game.member(online).hearts));
        } else hooks.death(id, at);
        if (killer != null && result.gained()) {
            game.apply(killer);
            game.tell(killer, "gain", LifestealPlugin.arg("n", game.member(killer).hearts));
            if (online == null) hooks.kill(killer, id, at, result.eliminated());
            else hooks.kill(killer, online, at, result.eliminated());
        }
        if (result.eliminated()) game.announce("eliminated", id);
    }
    @EventHandler public void leave(PlayerQuitEvent e) {
        var p = e.getPlayer();
        UUID id = p.getUniqueId();
        if (p.getServer().isStopping() || !game.playing(p) || p.isDead() || tags.getOrDefault(id, 0L) <= game.now()) return;
        var chunk = p.getLocation().getChunk();
        if (tickets.merge(chunk, 1, Integer::sum) == 1) chunk.addPluginChunkTicket(game);
        Mannequin npc = p.getWorld().spawn(p.getLocation(), Mannequin.class, body -> {
            body.setProfile(ResolvableProfile.resolvableProfile(p.getPlayerProfile()));
            body.customName(game.display(p));
            body.setCustomNameVisible(true);
            body.setImmovable(true);
            body.setGravity(false);
            body.setPersistent(false);
            body.getAttribute(Attribute.MAX_HEALTH).setBaseValue(p.getAttribute(Attribute.MAX_HEALTH).getValue());
            body.setHealth(Math.max(0.01, p.getHealth()));
        });
        owners.put(npc.getUniqueId(), id);
        bodies.put(id, new Body(npc, address(p), tags.get(id), chunk));
    }
    void returned(Player p) {
        var body = bodies.get(p.getUniqueId());
        var member = game.season.members.get(p.getUniqueId());
        Double remaining = member == null ? null : member.loggedHealth;
        if (body != null) {
            remaining = body.npc.getHealth();
            remove(p.getUniqueId(), true);
        }
        if (remaining != null && remaining > 0) p.setHealth(Math.min(p.getHealth(), remaining));
        if (member != null) member.loggedHealth = null;
    }
    private void expire(UUID id) {
        var body = bodies.get(id);
        var member = game.season.members.get(id);
        if (member != null && body != null && !body.npc.isDead()) member.loggedHealth = body.npc.getHealth();
        remove(id, true);
    }
    private void remove(UUID id, boolean despawn) {
        var body = bodies.remove(id);
        if (body == null) return;
        owners.remove(body.npc.getUniqueId());
        if (despawn) body.npc.remove();
        if (tickets.merge(body.chunk, -1, Integer::sum) == 0) {
            tickets.remove(body.chunk);
            body.chunk.removePluginChunkTicket(game);
        }
    }
    void tick() {
        long now = game.now();
        boolean expired = false;
        for (var id : List.copyOf(bodies.keySet())) {
            if (Math.max(bodies.get(id).expires, tags.getOrDefault(id, 0L)) <= now || !game.live()) {
                expire(id);
                expired = true;
            }
        }
        if (expired) game.save();
        tags.values().removeIf(t -> t <= now);
    }
    void close() { List.copyOf(bodies.keySet()).forEach(this::expire); }
}
