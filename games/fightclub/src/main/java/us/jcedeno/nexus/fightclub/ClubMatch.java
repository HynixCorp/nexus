package us.jcedeno.nexus.fightclub;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.tournament.KnockoutTournament;
import us.jcedeno.nexus.game.world.DuelRings;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Main-thread adapter between the session, bracket, arena and per-viewer presentation. */
final class ClubMatch {
    final GameSession session;
    final DuelRings rings;
    final Equipment equipment;
    final NexusApi core;
    final int preparation, duel, sudden;
    private final int countdown;
    private final boolean hosted;
    private final Map<UUID, BossBar> bars = new HashMap<>();
    KnockoutTournament bracket;
    RoundPhase rounds;

    ClubMatch(GameSession session, NexusApi core, DuelRings rings, Equipment equipment, GameSettings cfg) {
        this.session = session;
        this.core = core;
        this.rings = rings;
        this.equipment = equipment;
        hosted = core.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        countdown = cfg.integer("fightclub.countdown-seconds", 15, 1, 300);
        preparation = cfg.integer("fightclub.preparation-seconds", 20, 1, 300);
        duel = cfg.integer("fightclub.duel-seconds", 90, 1, 1800);
        sudden = cfg.integer("fightclub.sudden-death-seconds", 15, 1, 300);
    }

    List<Participant> entrants() {
        return session.alive().stream().filter(p -> p.state() == Participant.State.ALIVE && p.player().isPresent()).toList();
    }

    private boolean canStart() {
        return rings.ready() && !core.status().drainRequested() && entrants().size() >= session.definition().minPlayers();
    }

    Phase lobby(boolean counting) {
        return new Phase() {
            public String id() { return counting ? "countdown" : "waiting"; }
            public GameState gameState() { return counting ? GameState.GAME_STATE_STARTING : GameState.GAME_STATE_WAITING; }
            public void onTick(long ticks) {
                if (!rings.ready()) {
                    try {
                        rings.tick();
                    } catch (RuntimeException failure) {
                        session.plugin().getLogger().log(Level.SEVERE, "Failed to build FightClub rings", failure);
                        session.end(List.of());
                        return;
                    }
                    if (rings.ready()) {
                        session.plugin().getLogger().info("FightClub arena ready");
                        Bukkit.getOnlinePlayers().forEach(p -> p.teleport(rings.stand(0)));
                    }
                    return;
                }
                if (!counting) {
                    if (!hosted && canStart()) session.transition(lobby(true));
                    return;
                }
                if (!canStart()) {
                    session.transition(lobby(false));
                    return;
                }
                if (ticks >= 20L * countdown) {
                    rounds = new RoundPhase(ClubMatch.this);
                    session.transition(rounds);
                } else if (ticks % 20 == 1) {
                    int left = countdown - (int) ticks / 20;
                    if (left <= 5 || left == countdown) broadcastTitle("countdown", Sound.BLOCK_NOTE_BLOCK_PLING, tag("seconds", left));
                    clock("countdown", left, countdown, BossBar.Color.YELLOW);
                }
            }
            public void onExit() { hideBars(); }
        };
    }

    void host(CommandSender sender, boolean start) {
        if (start && session.state() == GameState.GAME_STATE_WAITING && canStart()) {
            session.transition(lobby(true));
            return;
        }
        if (!start && session.state() == GameState.GAME_STATE_STARTING) {
            session.transition(lobby(false));
            broadcast("cancelled");
            return;
        }
        sender.sendMessage(text(sender, "unavailable", tag("min", session.definition().minPlayers())));
    }

    void welcome(Player player) {
        if (session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING) {
            if (!session.spectators().isSpectator(player)) {
                player.setGameMode(GameMode.ADVENTURE);
                player.getInventory().clear();
                resetFighter(player);
            }
        }
        if (rings.ready() && (bracket == null || bracket.assignment(player.getUniqueId()) == null)) player.teleport(rings.stand(0));
        player.sendMessage(text(player, session.spectators().isSpectator(player) ? "watch-help" : "play-help"));
        core.sidebars().show(player, viewer -> text(viewer, "title"), this::sidebar, 20);
    }

    private List<Component> sidebar(Player viewer) {
        List<Component> lines = new ArrayList<>();
        if (bracket == null) {
            String status = hosted ? "waiting-host" : "waiting";
            if (session.state() == GameState.GAME_STATE_STARTING) status = "starting";
            lines.add(text(viewer, rings.ready() ? status : "building"));
            lines.add(text(viewer, "field", tag("count", entrants().size()), tag("cap", session.definition().maxPlayers())));
        } else {
            UUID id = viewer.getUniqueId();
            lines.add(text(viewer, "round", tag("round", bracket.round())));
            lines.add(text(viewer, "remaining", tag("count", bracket.remaining())));
            lines.add(text(viewer, "victories", tag("wins", bracket.victories(id))));
            var bout = bracket.assignment(id);
            if (bout != null) {
                lines.add(text(viewer, "opponent", tag("player", name(bout.opponent(id)))));
            } else {
                bracket.liveBouts().stream().sorted(Comparator.comparingInt(KnockoutTournament.Bout::ring)).limit(3)
                    .forEach(b -> lines.add(text(viewer, "pair", tag("left", name(b.left())), tag("right", name(b.right())))));
            }
        }
        return lines;
    }

    static void resetFighter(Player p) {
        p.clearActivePotionEffects();
        p.setAbsorptionAmount(0);
        p.setHealth(p.getAttribute(Attribute.MAX_HEALTH).getValue());
        p.setFoodLevel(20);
        p.setSaturation(5);
        p.setFireTicks(0);
        p.setFallDistance(0);
        p.setNoDamageTicks(0);
    }

    String name(UUID id) { return session.participant(id).map(Participant::name).orElse(id.toString()); }

    static TagResolver tag(String key, Object value) { return Placeholder.unparsed(key, String.valueOf(value)); }

    Component text(Audience viewer, String key, TagResolver... args) {
        return core.messages().translate(viewer, "fightclub." + key, args);
    }

    void broadcast(String key, TagResolver... args) {
        Bukkit.getOnlinePlayers().forEach(p -> p.sendMessage(text(p, key, args)));
    }

    void broadcastTitle(String key, Sound sound, TagResolver... args) {
        for (var player : Bukkit.getOnlinePlayers()) {
            player.showTitle(Title.title(text(player, key, args), Component.empty(),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150))));
            player.playSound(player, sound, 0.7f, 1f);
        }
    }

    void clock(String key, int left, int duration, BossBar.Color color) {
        for (var p : Bukkit.getOnlinePlayers()) {
            BossBar bar = bars.computeIfAbsent(p.getUniqueId(), id -> {
                var created = BossBar.bossBar(Component.empty(), 1, color, BossBar.Overlay.PROGRESS);
                p.showBossBar(created);
                return created;
            });
            bar.name(text(p, key, tag("seconds", left)));
            bar.color(color);
            bar.progress(Math.clamp((float) left / duration, 0, 1));
        }
    }

    void leave(Player player) {
        var bar = bars.remove(player.getUniqueId());
        if (bar != null) player.hideBossBar(bar);
        core.sidebars().hide(player);
    }

    void hideBars() {
        bars.forEach((id, bar) -> {
            var p = Bukkit.getPlayer(id);
            if (p != null) p.hideBossBar(bar);
        });
        bars.clear();
    }

    void close() {
        hideBars();
        Bukkit.getOnlinePlayers().forEach(core.sidebars()::hide);
    }
}
