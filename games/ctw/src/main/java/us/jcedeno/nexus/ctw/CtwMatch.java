package us.jcedeno.nexus.ctw;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class CtwMatch {
    final GameSession session;
    final NexusApi api;
    final Rules rules;
    final Arena arena;
    final Objectives objectives;
    final Rosters teams = new Rosters();
    private final Kits kits;
    private final GameMessages messages;
    private final boolean custom;
    private boolean requested;
    private final Map<UUID, Long> respawns = new HashMap<>();
    private final Map<UUID, Long> pads = new HashMap<>();
    private final Map<Objectives.Wool, Long> alerts = new HashMap<>();
    private long tick;

    CtwMatch(GameSession session, NexusApi api, Rules rules, Arena arena, Kits kits) {
        this.session = session;
        this.api = api;
        this.rules = rules;
        this.arena = arena;
        this.kits = kits;
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        objectives = new Objectives(arena, rules.wools());
        messages = new GameMessages(session.plugin());
        session.plugin().getServer().getPluginManager().registerEvents(new CtwEvents(this), session.plugin());
    }

    Phase waiting() {
        return new WaitingPhase(session, this::playing) {
            @Override public void onTick(long t) {
                try {
                    if (!arena.prepare()) return;
                } catch (RuntimeException failure) {
                    session.plugin().getLogger().log(Level.SEVERE, "Could not prepare the CTW arena", failure);
                    session.end(List.of());
                    return;
                }
                if (!readyToStart() || (custom && !requested)) return;
                session.transition(new CountdownPhase(session, CtwMatch.this::waiting, CtwMatch.this::playing) {
                    @Override public void onTick(long t) {
                        if (readyToStart()) super.onTick(t);
                        else { requested = false; session.transition(waiting()); }
                    }
                });
            }
        };
    }

    private boolean readyToStart() {
        return !api.status().drainRequested() && session.tournamentReady() && session.alive().size() >= rules.minimum()
            && session.alive().stream().allMatch(p -> p.state() == Participant.State.ALIVE);
    }

    private Phase playing() {
        teams.draft(session);
        return new Phase() {
            @Override public String id() { return "ctw"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() {
                teams.apply(session);
                for (var p : session.alive()) {
                    session.stat(p.uuid(), "games_played", 1);
                    p.player().ifPresent(CtwMatch.this::spawn);
                }
                messages.broadcast("ctw.start");
            }
            @Override public void onTick(long t) { advance(t); }
        };
    }

    private void advance(long elapsed) {
        tick = elapsed;
        for (var w : objectives.all) {
            if (w.drop != null && (tick >= w.returnAt || !w.drop.isValid() || w.drop.getY() < StrandGenerator.FLOOR - 3))
                returned(w);
        }
        for (var p : session.alive()) {
            if (p.state() != Participant.State.ALIVE) continue;
            p.player().filter(player -> !player.isDead()).ifPresent(player -> {
                if (respawns.getOrDefault(p.uuid(), Long.MAX_VALUE) <= tick) spawn(player);
                if (tick % 20 == 0) status(player);
            });
        }
        if (tick % 20 == 0) updateNameTags();
        boolean west = contesting(Side.WEST), east = contesting(Side.EAST);
        if (!west || !east) finish(west == east ? null : west ? Side.WEST : Side.EAST);
        else if (tick >= rules.seconds() * 20L) {
            int order = Integer.compare(objectives.score(Side.WEST), objectives.score(Side.EAST));
            if (order == 0) order = Long.compare(kills(Side.WEST), kills(Side.EAST));
            finish(order == 0 ? null : order > 0 ? Side.WEST : Side.EAST);
        }
    }

    private void status(Player player) {
        Long until = respawns.get(player.getUniqueId());
        var text = until == null ? messages.text(player, "ctw.score",
            Placeholder.unparsed("west", Integer.toString(objectives.score(Side.WEST))),
            Placeholder.unparsed("east", Integer.toString(objectives.score(Side.EAST))),
            Placeholder.unparsed("time", Long.toString(rules.seconds() - tick / 20)))
            : messages.text(player, "ctw.respawn", Placeholder.unparsed("seconds", Long.toString(Math.ceilDiv(until - tick, 20))));
        player.sendActionBar(text);
    }

    private void updateNameTags() {
        for (Player viewer : arena.world.getPlayers()) {
            for (Side side : Side.values()) {
                var team = viewer.getScoreboard().getEntryTeam(teams.members(session, side).getFirst().name());
                if (team == null || !team.getName().startsWith("nxgame_")) continue;
                var colour = side == Side.WEST ? NamedTextColor.RED : NamedTextColor.BLUE;
                var prefix = messages.text(viewer, side == Side.WEST ? "ctw.tag-west" : "ctw.tag-east").append(Component.space());
                if (team.color() != colour) team.color(colour);
                if (!team.prefix().equals(prefix)) team.prefix(prefix);
            }
        }
    }

    private boolean contesting(Side side) {
        return session.alive().stream().anyMatch(p -> teams.side(p.uuid()) == side);
    }

    private long kills(Side side) {
        return teams.members(session, side).stream().mapToLong(p -> p.stat("kills")).sum();
    }

    Side side(Player player) { return teams.side(player.getUniqueId()); }
    boolean live() { return session.state() == GameState.GAME_STATE_IN_GAME; }
    boolean active(Player p) {
        return live() && side(p) != null && arena.world.equals(p.getWorld()) && !respawns.containsKey(p.getUniqueId())
            && session.participant(p.getUniqueId()).filter(member -> member.state() == Participant.State.ALIVE).isPresent();
    }

    boolean vulnerable(Player p) { return active(p) && !arena.sanctuary(side(p), p.getLocation()); }

    private void spawn(Player p) {
        respawns.remove(p.getUniqueId());
        p.teleport(arena.spawn(side(p)));
        p.setGameMode(GameMode.SURVIVAL);
        p.setVelocity(new Vector());
        p.setFallDistance(0);
        p.setFireTicks(0);
        p.setFoodLevel(20);
        p.setSaturation(10);
        p.setHealth(p.getAttribute(Attribute.MAX_HEALTH).getValue());
        p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        kits.equip(p, side(p));
        String sideKey = side(p) == Side.WEST ? "ctw.west" : "ctw.east";
        p.sendMessage(messages.text(p, rules.wools() == 1 ? sideKey + "-blitz" : sideKey));
    }

    void entered(Player p) {
        if (!live()) return;
        if (side(p) == null || !session.alive().stream().anyMatch(member -> member.uuid().equals(p.getUniqueId()))
                || respawns.containsKey(p.getUniqueId())) {
            p.setGameMode(GameMode.SPECTATOR);
            p.teleport(arena.overlook());
        }
    }

    void moved(Player p, Location to) {
        if (!active(p) || p.isDead() || !arena.world.equals(to.getWorld())) return;
        if (to.getY() < StrandGenerator.FLOOR - 5) {
            die(p);
            p.setGameMode(GameMode.SPECTATOR);
            p.teleport(arena.overlook());
            return;
        }
        for (var w : objectives.all) {
            if (w.owner == side(p) || !w.atHome() || alerts.getOrDefault(w, 0L) > tick
                    || arena.home(w.owner, w.index).getLocation().clone().add(.5, .5, .5).distanceSquared(to)
                        > rules.alertRadius() * rules.alertRadius()) continue;
            alerts.put(w, tick + rules.alertSeconds() * 20L);
            for (var member : teams.members(session, w.owner))
                member.player().ifPresent(viewer -> viewer.sendMessage(messages.text(viewer, "ctw.alert", woolName(w))));
        }
        int x = Math.abs(to.getBlockX()), z = Math.abs(to.getBlockZ());
        boolean pad = x == 10 && z == 0, vent = x == 8 && z == 8;
        if ((!pad && !vent) || to.getY() < StrandGenerator.FLOOR + .9 || to.getY() > StrandGenerator.FLOOR + 1.3
                || pads.getOrDefault(p.getUniqueId(), 0L) > tick) return;
        pads.put(p.getUniqueId(), tick + rules.padCooldown());
        p.setVelocity(new Vector(pad ? -Math.signum(to.getBlockX()) * .8 : 0, pad ? rules.padLift() : rules.ventLift(), 0));
        arena.world.spawnParticle(Particle.GUST, to, 1);
        arena.world.playSound(to, Sound.ENTITY_WIND_CHARGE_WIND_BURST, 0.6f, 1f);
    }

    private static net.kyori.adventure.text.minimessage.tag.resolver.TagResolver woolName(Objectives.Wool w) {
        return Placeholder.component("wool", Component.translatable(w.material().translationKey()));
    }

    void take(Objectives.Wool w, Player player) {
        if (!active(player) || !objectives.take(w, player, side(player))) return;
        session.stat(player.getUniqueId(), "wools_picked_up", 1);
        messages.broadcast("ctw.pickup", woolName(w), Placeholder.component("player", player.displayName()));
    }

    void returned(Objectives.Wool w) {
        objectives.restore(w);
        messages.broadcast("ctw.return", woolName(w));
    }

    void release(Player player) { objectives.release(player, tick + rules.returnSeconds() * 20L); }

    void capture(Objectives.Wool w, Player p) {
        objectives.capture(w, p);
        session.stat(p.getUniqueId(), "wools_captured", 1);
        api.cosmetics().objective(p, arena.target(side(p), w.index).getLocation(), "wool");
        messages.broadcast("ctw.capture", woolName(w), Placeholder.component("player", p.displayName()));
        if (objectives.score(side(p)) == rules.wools()) finish(side(p));
    }

    void die(Player p) {
        if (!active(p)) return;
        UUID id = p.getUniqueId();
        var hits = session.consumeHitHistory(id);
        session.stat(id, "deaths", 1);
        if (!hits.isEmpty()) {
            UUID killer = hits.getFirst();
            session.stat(killer, "kills", 1);
            if (objectives.carried(p) != null) session.stat(killer, "carrier_kills", 1);
            session.participant(killer).flatMap(Participant::player)
                .ifPresent(attacker -> api.cosmetics().kill(attacker, p, p.getLocation(), false));
        }
        api.cosmetics().death(p, p.getLocation());
        release(p);
        respawns.put(id, tick + 20L * rules.respawnSeconds());
    }

    private void finish(Side winner) {
        var winners = winner == null ? List.<Participant>of() : teams.members(session, winner);
        if (winner != null) teams.members(session, winner.enemy()).forEach(p -> session.stat(p.uuid(), "losses", 1));
        api.cosmetics().victory(winners.stream().flatMap(p -> p.player().stream()).toList(),
            Duration.ofSeconds(GameSettings.of(session).integer("game.recycle-seconds", 10, 0, 3600)));
        session.end(winners);
    }

    void cleanup() {
        for (Player p : arena.world.getPlayers()) if (objectives.carried(p) != null) {
            p.getInventory().setItem(Objectives.SLOT, null);
            p.setGlowing(false);
        }
        for (var w : objectives.all) if (w.drop != null) w.drop.remove();
    }

    boolean host(Player p) {
        return custom && (api.context().ownerUuid().filter(p.getUniqueId().toString()::equalsIgnoreCase).isPresent() || p.hasPermission("nexus.ctw.host"));
    }

    int hostAction(Player p, String action) {
        if (!host(p)) return 0;
        if (action.equals("start") && session.state() == GameState.GAME_STATE_WAITING && readyToStart()) requested = true;
        else if (action.equals("cancel") && requested && !live() && session.state() != GameState.GAME_STATE_ENDING) {
            requested = false;
            session.transition(waiting());
        } else { p.sendMessage(messages.text(p, "ctw.unavailable")); return 0; }
        p.sendMessage(messages.text(p, "ctw.host-" + action));
        return 1;
    }

    int select(Player p, String choice) {
        kits.select(p, choice);
        p.sendMessage(messages.text(p, "ctw.kit-" + choice));
        return 1;
    }
}
