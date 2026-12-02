package us.jcedeno.nexus.hungergames;

import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.core.NexusApi;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.*;
import org.bukkit.block.Chest;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.Inventory;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.*;
import us.jcedeno.nexus.game.loot.RefillOnOpen;

final class MatchEvents implements Listener {
    private final Match match;
    private final Map<UUID, Set<ArenaPlan.Block>> looted = new HashMap<>();
    private final RefillOnOpen<ArenaPlan.Block> chests = new RefillOnOpen<>();

    MatchEvents(Match match) { this.match = match; }

    @EventHandler public void participant(ParticipantJoinEvent e) {
        if (e.session() == match.session) e.participant().player().ifPresent(p -> {
            match.admit(p);
            match.sidebar(p);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(match.plugin, () -> {
            if (!p.isOnline() || !match.session.spectators().isSpectator(p)) return;
            if (match.running()) p.teleport(match.arena.world.getSpawnLocation());
            match.sidebar(p);
            p.sendMessage(match.text(p, "spectating"));
        });
    }

    @EventHandler public void quit(PlayerQuitEvent e) {
        match.parties.leave(e.getPlayer().getUniqueId());
        match.api.sidebars().hide(e.getPlayer());
    }

    @EventHandler(ignoreCancelled = true)
    public void move(PlayerMoveEvent e) {
        if (!match.running() || match.stage != Match.Stage.PEDESTALS || !match.alive(e.getPlayer()) || !e.hasChangedPosition()) return;
        var index = match.seats.get(e.getPlayer().getUniqueId());
        if (index == null) return;
        Location anchor = match.arena.seat(index), to = e.getTo();
        if (to.getWorld() == anchor.getWorld() && Math.abs(to.getX() - anchor.getX()) < 0.42 &&
            Math.abs(to.getZ() - anchor.getZ()) < 0.42 && Math.abs(to.getY() - anchor.getY()) < 0.1) return;
        if (match.rules.explosive()) {
            e.getPlayer().getWorld().spawnParticle(Particle.EXPLOSION, e.getFrom(), 1);
            match.session.participant(e.getPlayer().getUniqueId()).ifPresent(p -> match.session.eliminate(p, EliminationCause.DISQUALIFIED));
        } else {
            anchor.setYaw(to.getYaw());
            anchor.setPitch(to.getPitch());
            e.setTo(anchor);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        if (!match.playing() || !match.alive(p) || (match.stage == Match.Stage.GRACE &&
                e.getDamageSource().getCausingEntity() instanceof Player)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true) public void death(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        if (!match.running() || !match.alive(p)) return;
        e.deathMessage(null);
        match.session.participant(p.getUniqueId()).ifPresent(victim ->
            match.session.eliminate(victim, p.getKiller() == null ? EliminationCause.ENVIRONMENT : EliminationCause.KILLED));
    }

    @EventHandler public void eliminated(ParticipantEliminatedEvent e) {
        if (e.session() != match.session || !match.running()) return;
        e.participant().player().ifPresent(p -> {
            p.getWorld().strikeLightningEffect(p.getLocation());
            p.sendMessage(match.text(p, "spectating"));
        });
        Bukkit.getOnlinePlayers().forEach(p -> p.playSound(p, Sound.ENTITY_GENERIC_EXPLODE, 0.7f, 0.7f));
    }

    @EventHandler public void respawn(PlayerRespawnEvent e) {
        if (match.arena.world != null && !match.alive(e.getPlayer())) {
            e.setRespawnLocation(match.arena.world.getSpawnLocation());
            Bukkit.getScheduler().runTask(match.plugin, () -> {
                if (e.getPlayer().isOnline() && !match.alive(e.getPlayer())) match.session.spectators().makeSpectator(e.getPlayer());
            });
        }
    }

    @EventHandler public void ended(GameEndEvent e) {
        if (e.session() == match.session) match.recycle();
    }

    @EventHandler public void hunger(FoodLevelChangeEvent e) { if (!match.playing()) e.setCancelled(true); }
    @EventHandler public void build(BlockPlaceEvent e) { e.setCancelled(true); }
    @EventHandler public void mine(BlockBreakEvent e) { e.setCancelled(true); }
    @EventHandler public void portal(PlayerPortalEvent e) { e.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent e) { if (!match.playing()) e.setCancelled(true); }

    @EventHandler public void interact(PlayerInteractEvent e) {
        if (!match.playing() || !match.alive(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void openChest(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player p)) return;
        Inventory inv = e.getInventory();
        Location loc = inv.getLocation();
        if (loc == null || !(inv.getHolder(false) instanceof Chest)) return;
        if (!match.playing() || !match.alive(p) || loc.getWorld() != match.arena.world) {
            e.setCancelled(true);
            return;
        }
        var pos = new ArenaPlan.Block(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        boolean supply = match.drops.landed(pos);
        var tier = supply ? ArenaPlan.Tier.FEAST : match.arena.plan.tier(pos);
        if (tier == null || (tier == ArenaPlan.Tier.FEAST && !supply && !match.feastOpen)) {
            e.setCancelled(true);
            return;
        }
        // Replace contents once per refill epoch, even when several players open the chest together.
        int generation = tier == ArenaPlan.Tier.FEAST ? 0 : match.lootGeneration;
        chests.fill(pos, inv, generation, (block, inventory, epoch) -> {
            long seed = match.rules.seed() ^ (long) block.hashCode() * 0x9E3779B97F4A7C15L ^ epoch;
            match.loot.fill(inventory, tier, seed);
        });
        match.session.stat(p.getUniqueId(), "chests_opened", 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void lootChest(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !match.playing() || !match.alive(player)
                || event.getClickedInventory() != event.getView().getTopInventory()
                || !(event.getClickedInventory().getHolder(false) instanceof Chest)
                || event.getCurrentItem() == null || event.getCurrentItem().isEmpty()) return;
        switch (event.getAction()) {
            case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, PICKUP_SOME, MOVE_TO_OTHER_INVENTORY, HOTBAR_SWAP -> {
                var location = event.getClickedInventory().getLocation();
                if (location == null || location.getWorld() != match.arena.world) return;
                var position = new ArenaPlan.Block(location.getBlockX(), location.getBlockY(), location.getBlockZ());
                if (match.arena.plan.tier(position) == null && !match.drops.landed(position)) return;
                if (looted.computeIfAbsent(player.getUniqueId(), ignored -> new HashSet<>()).add(position)) {
                    match.session.stat(player.getUniqueId(), "chests_looted", 1);
                }
            }
            default -> { }
        }
    }

    void closeChestViews() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof Chest) p.closeInventory();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectileCosmetic(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player && match.playing() && match.alive(player)) {
            NexusApi.get().cosmetics().projectile(player, event.getEntity());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void eliminationCosmetic(ParticipantEliminatedEvent event) {
        if (event.session() != match.session || event.cause() == EliminationCause.DISQUALIFIED
                || event.cause() == EliminationCause.DISCONNECTED) return;
        event.participant().player().ifPresent(victim -> {
            var at = victim.getLocation();
            var cosmetics = NexusApi.get().cosmetics();
            cosmetics.death(victim, at);
            event.killer().flatMap(Participant::player)
                .ifPresent(killer -> cosmetics.kill(killer, victim, at, true));
        });
    }

    @EventHandler
    public void victoryCosmetic(GameEndEvent event) {
        if (event.session() != match.session || event.winners().isEmpty()) return;
        var online = event.winners().stream().flatMap(winner -> winner.player().stream()).toList();
        if (!online.isEmpty()) {
            var duration = Duration.ofSeconds(match.rules.recycle());
            NexusApi.get().cosmetics().victory(online, duration);
        }
    }
}
