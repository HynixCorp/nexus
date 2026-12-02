package us.jcedeno.nexus.walls;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import java.time.Duration;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.*;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class WallsMatch {
    final GameSession game;
    final Rules rules;
    final Basin basin;
    final Abilities abilities;
    final NexusApi api;
    final GameMessages messages;
    final boolean custom;
    final Map<UUID, String> tickets = new HashMap<>();
    final Set<UUID> recalling = new HashSet<>();
    private final Set<Integer> cores = new HashSet<>();
    Map<UUID, Integer> sides = Map.of();
    long clock;
    boolean combat;
    private long opened;
    private boolean requested;
    private final java.util.function.BooleanSupplier arenaReady;

    WallsMatch(GameSession game, Rules rules, Basin basin, java.util.function.BooleanSupplier arenaReady) {
        this.game = game;
        this.rules = rules;
        this.basin = basin;
        this.arenaReady = arenaReady;
        api = NexusApi.get();
        messages = new GameMessages(game.plugin());
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        abilities = new Abilities(this);
        game.plugin().getServer().getPluginManager().registerEvents(new WallsEvents(this), game.plugin());
    }

    boolean inLobby() {
        return game.state() == GameState.GAME_STATE_WAITING || game.state() == GameState.GAME_STATE_STARTING;
    }
    boolean playing() { return game.state() == GameState.GAME_STATE_IN_GAME; }
    int side(Player p) { return sides.getOrDefault(p.getUniqueId(), -1); }
    boolean fighter(Player p) {
        return playing() && p.getWorld() == basin.world && side(p) >= 0 && !recalling.contains(p.getUniqueId())
            && p.getGameMode() == GameMode.SURVIVAL && alive(p);
    }
    private boolean alive(Player p) {
        return game.participant(p.getUniqueId()).filter(m -> m.state() == Participant.State.ALIVE).isPresent();
    }

    void assigned(MatchAssignments.Arrival arrival) {
        if (!inLobby()) return;
        if (arrival.party().size() == 1) tickets.remove(arrival.recipient());
        else arrival.party().forEach(id -> tickets.put(id, "party/" + arrival.ticketId()));
    }

    private boolean rosterReady() {
        if (api.status().drainRequested() || game.alive().size() < rules.minimum()
            || game.alive().stream().anyMatch(p -> p.state() != Participant.State.ALIVE)) return false;
        return new HashSet<>(KeepTeams.plan(game, tickets).values()).size() >= 2;
    }

    boolean host(Player p) {
        return custom && (p.hasPermission("nexus.walls.host") || api.context().ownerUuid().filter(p.getUniqueId().toString()::equalsIgnoreCase).isPresent());
    }
    int control(Player p, boolean start) {
        if (!host(p) || !inLobby() || (start && (!rosterReady() || requested))) return tell(p, "host-unavailable");
        requested = start;
        if (!start && game.state() == GameState.GAME_STATE_STARTING) game.transition(waiting());
        return tell(p, start ? "host-start" : "host-cancel");
    }

    Phase waiting() {
        return new WaitingPhase(game, this::battle) {
            @Override public void onTick(long ticks) {
                if ((custom && !requested) || ticks % 10 != 1 || !arenaReady.getAsBoolean() || !rosterReady()) return;
                game.transition(new CountdownPhase(game, WallsMatch.this::waiting, WallsMatch.this::battle) {
                    @Override public void onTick(long time) {
                        if (rosterReady()) super.onTick(time);
                        else {
                            requested = false;
                            game.transition(waiting());
                        }
                    }
                });
            }
        };
    }

    private Phase battle() {
        sides = KeepTeams.plan(game, tickets);
        return new Phase() {
            public String id() { return "walls"; }
            public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            public void onEnter() {
                KeepTeams.apply(game, sides);
                for (int keep : new HashSet<>(sides.values())) {
                    basin.stock(keep);
                    if (rules.classes()) cores.add(keep);
                }
                for (var member : game.alive()) {
                    game.stat(member.uuid(), "games_played", 1);
                    member.player().ifPresent(p -> {
                        p.getInventory().clear();
                        p.setGameMode(GameMode.SURVIVAL);
                        p.teleport(basin.spawn(side(p)));
                        p.setHealth(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
                        p.setFoodLevel(20);
                        p.setSaturation(5);
                        p.setFireTicks(0);
                        p.setFallDistance(0);
                        if (rules.classes()) abilities.kit(p);
                        tell(p, "home", team(p, side(p)), number("seconds", rules.prep()));
                    });
                }
            }
            public void onTick(long tick) { advance(tick); }
        };
    }

    private void advance(long tick) {
        clock = tick;
        var standing = game.alive().stream().map(p -> sides.get(p.uuid())).distinct().toList();
        if (standing.size() < 2) {
            var winners = game.participants().stream().filter(p -> sides.containsKey(p.uuid())
                && standing.contains(sides.get(p.uuid()))).toList();
            if (!winners.isEmpty()) {
                for (UUID id : sides.keySet()) if (!standing.contains(sides.get(id))) game.stat(id, "losses", 1);
                game.plugin().getServer().getOnlinePlayers().forEach(p -> tell(p, "winner", team(p, standing.getFirst())));
                api.cosmetics().victory(winners.stream().flatMap(p -> p.player().stream()).toList(),
                    Duration.ofSeconds(rules.settings().integer("game.recycle-seconds", 12, 0, 3600)));
            }
            game.end(winners);
            return;
        }
        abilities.tick(tick);
        if (!combat && tick >= rules.prep() * 20L && basin.drop()) {
            combat = true;
            opened = tick;
            messages.broadcast("walls.drop");
        }
        if (!combat && tick % 20 == 0) {
            for (Player p : basin.world.getPlayers()) {
                if (fighter(p) && !basin.quadrant(side(p), p.getLocation())) {
                    p.leaveVehicle();
                    p.teleport(basin.spawn(side(p)));
                }
                p.sendActionBar(text(p, "time", number("seconds", Math.max(0, rules.prep() - tick / 20))));
            }
        }
        if (combat && (tick - opened) % 20 == 0) {
            basin.shrink(tick - opened);
            for (int side : Set.copyOf(cores)) if (!basin.world.getWorldBorder().isInside(basin.core(side).getLocation().clone().add(.5, 0, .5)))
                removeCore(side, null);
        }
    }

    void joined(Player p) {
        if (inLobby() && alive(p)) {
            p.setGameMode(GameMode.ADVENTURE);
            tell(p, "ready");
            if (rules.classes()) tell(p, "classes");
        } else if (playing() && !alive(p)) {
            p.teleport(basin.spawn(0).add(0, rules.height(), 0));
        } else if (playing() && recalling.contains(p.getUniqueId()) && !p.isDead()) {
            p.teleport(respawn(p));
            respawned(p);
        }
    }

    int core(Block block) {
        for (int side : cores) if (basin.core(side).equals(block)) return side;
        return -1;
    }

    void removeCore(int side, Player attacker) {
        if (!cores.remove(side)) return;
        Block core = basin.core(side);
        core.setType(Material.AIR, false);
        if (attacker != null) {
            game.stat(attacker.getUniqueId(), "cores_destroyed", 1);
            api.cosmetics().objective(attacker, core.getLocation(), "core");
        }
        game.plugin().getServer().getOnlinePlayers().forEach(p -> {
            if (attacker == null) tell(p, "border-core", team(p, side));
            else tell(p, "broken", team(p, side), unparsed("actor", attacker.getName()));
        });
    }

    void death(Player victim, GameSession.EliminationCause cause) {
        if (!fighter(victim)) return;
        UUID id = victim.getUniqueId();
        api.cosmetics().death(victim, victim.getLocation());
        if (!cores.contains(side(victim))) {
            game.eliminate(game.participant(id).orElseThrow(), cause);
            return;
        }
        recalling.add(id);
        var hits = game.consumeHitHistory(id);
        game.stat(id, "deaths", 1);
        if (!hits.isEmpty()) {
            var killer = game.participant(hits.getFirst()).orElseThrow();
            game.stat(killer.uuid(), "kills", 1);
            hits.stream().skip(1).forEach(a -> game.stat(a, "assists", 1));
            killer.player().ifPresent(p -> api.cosmetics().kill(p, victim, victim.getLocation(), false));
            messages.broadcast("walls.kill", unparsed("actor", killer.name()), unparsed("victim", victim.getName()));
        }
    }

    void eliminated(ParticipantEliminatedEvent e) {
        if (!playing() || e.session() != game) return;
        e.killer().ifPresent(killer -> {
            game.stat(killer.uuid(), "final_kills", 1);
            killer.player().ifPresent(p -> e.participant().player().ifPresent(v -> api.cosmetics().kill(p, v, v.getLocation(), true)));
        });
        recalling.remove(e.participant().uuid());
    }

    Location respawn(Player p) {
        if (recalling.contains(p.getUniqueId()) && playing()) return basin.spawn(side(p));
        return basin.spawn(0).add(0, rules.height(), 0);
    }
    void respawned(Player p) {
        if (playing() && recalling.remove(p.getUniqueId()) && alive(p)) {
            p.setGameMode(GameMode.SURVIVAL);
            tell(p, "revived");
        } else if (side(p) >= 0) game.spectators().makeSpectator(p);
    }

    static TagResolver number(String key, long value) { return unparsed(key, Long.toString(value)); }
    Component text(Player p, String key, TagResolver... args) { return messages.text(p, "walls." + key, args); }
    private TagResolver team(Player p, int side) { return component("team", text(p, "team." + side)); }
    int tell(Player p, String key, TagResolver... args) { p.sendMessage(text(p, key, args)); return 1; }
}
