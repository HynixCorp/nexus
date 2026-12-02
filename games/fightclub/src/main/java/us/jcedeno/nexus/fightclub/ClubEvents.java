package us.jcedeno.nexus.fightclub;

import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.core.NexusApi;
import java.time.Duration;
import com.destroystokyo.paper.event.block.AnvilDamagedEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.tournament.KnockoutTournament;
import us.jcedeno.nexus.proto.v1.GameState;

/** Arena isolation. Only the two assigned opponents may hurt one another. */
final class ClubEvents implements Listener {
    private final ClubMatch match;
    private final NamespacedKey shotRound;

    ClubEvents(ClubMatch match) {
        this.match = match;
        shotRound = new NamespacedKey(match.session.plugin(), "shot_round");
    }

    private boolean currentShot(Projectile shot) {
        return match.bracket != null && shot.getPersistentDataContainer().getOrDefault(
            shotRound, PersistentDataType.INTEGER, 0) == match.bracket.round();
    }

    private KnockoutTournament.Bout bout(Player p) {
        return match.bracket == null ? null : match.bracket.assignment(p.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void joined(PlayerJoinEvent event) {
        var p = event.getPlayer();
        // The framework admits the player or applies spectator mode in its join handler.
        Bukkit.getScheduler().runTask(match.session.plugin(), () -> { if (p.isOnline()) match.welcome(p); });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        var p = event.getPlayer();
        if (match.session.state() == GameState.GAME_STATE_IN_GAME && match.bracket != null) {
            match.rounds.settleFirstHits();
            if (match.bracket.contains(p.getUniqueId())) match.rounds.disqualify(p.getUniqueId());
        }
        match.leave(p);
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() == match.session && match.bracket != null) match.rounds.lost(event.participant().uuid());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player target)) return;
        var source = event.getDamageSource().getCausingEntity();
        var direct = event.getDamageSource().getDirectEntity();
        if (direct instanceof Projectile shot && !currentShot(shot)) {
            event.setCancelled(true);
            return;
        }
        if (!(source instanceof Player attacker) || match.bracket == null ||
            !match.bracket.opponents(attacker.getUniqueId(), target.getUniqueId()) || match.rounds.decided(bout(target)))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hit(EntityDamageEvent event) {
        if (match.bracket != null && event.getEntity() instanceof Player target &&
            event.getDamageSource().getCausingEntity() instanceof Player attacker)
            match.rounds.recordHit(attacker.getUniqueId(), target.getUniqueId(), event.getFinalDamage());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void knockout(PlayerDeathEvent event) {
        var victim = event.getPlayer();
        if (bout(victim) == null) return;
        // Paper cancels the vanilla death screen and drops. The session records the killing blow.
        event.setCancelled(true);
        event.setReviveHealth(1);
        match.session.participant(victim.getUniqueId()).ifPresent(p -> match.session.eliminate(p, EliminationCause.KILLED));
    }

    @EventHandler(ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (!match.rings.ready() || !event.hasChangedPosition()) return;
        var p = event.getPlayer();
        if (match.session.spectators().isSpectator(p)) return;
        var bout = bout(p);
        if (bout != null) {
            if (!match.rings.inPit(event.getTo(), bout.ring())) event.setTo(event.getFrom());
        } else if (!match.rings.inStand(event.getTo())) event.setTo(event.getFrom());
    }

    @EventHandler(ignoreCancelled = true)
    public void recover(EntityRegainHealthEvent event) {
        if (event.getEntity() instanceof Player p && bout(p) != null && match.rounds.sudden()) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (bout(event.getPlayer()) == null || match.rounds.sudden()) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void splash(PotionSplashEvent event) {
        if (!(event.getPotion().getShooter() instanceof Player source) || bout(source) == null ||
            !currentShot(event.getPotion()) || match.rounds.sudden()) {
            event.setCancelled(true);
            return;
        }
        for (var target : event.getAffectedEntities()) {
            if (!source.equals(target) && !match.bracket.opponents(source.getUniqueId(), target.getUniqueId()))
                event.setIntensity(target, 0);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        var shot = event.getEntity();
        if (!(shot.getShooter() instanceof Player p)) return;
        if (bout(p) == null) event.setCancelled(true);
        else shot.getPersistentDataContainer().set(shotRound, PersistentDataType.INTEGER, match.bracket.round());
    }

    @EventHandler public void hunger(FoodLevelChangeEvent e) {
        if (e.getEntity() instanceof Player p && bout(p) == null) e.setCancelled(true);
    }
    @EventHandler public void preserveAnvil(AnvilDamagedEvent e) { e.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent e) { e.setCancelled(true); }
    @EventHandler public void pickup(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player) e.setCancelled(true); }
    @EventHandler public void arrow(PlayerPickupArrowEvent e) { e.setCancelled(true); }
    @EventHandler public void place(BlockPlaceEvent e) { e.setCancelled(true); }
    @EventHandler public void breakBlock(BlockBreakEvent e) { e.setCancelled(true); }

    @EventHandler public void interact(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        Material block = e.getClickedBlock().getType();
        boolean anvil = block == Material.ANVIL || block == Material.CHIPPED_ANVIL || block == Material.DAMAGED_ANVIL;
        if (anvil && (bout(e.getPlayer()) != null || match.bracket == null ||
            !match.bracket.contains(e.getPlayer().getUniqueId()))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectileCosmetic(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player && bout(player) != null) {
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
            var duration = Duration.ofSeconds(GameSettings.of(match.session).integer("game.recycle-seconds", 15, 0, 3600));
            NexusApi.get().cosmetics().victory(online, duration);
        }
    }
}
