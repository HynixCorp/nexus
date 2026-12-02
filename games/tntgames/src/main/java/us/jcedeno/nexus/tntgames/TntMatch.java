package us.jcedeno.nexus.tntgames;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;

/** Coordinates the single match, with independent sub-rounds for TNT Tag. */
final class TntMatch implements Phase {
    private static final int PROJECTILE_TTL = 200;
    private static final int SNOWBALL_SLOT = 1;
    private static final int WIND_SLOT = 1;

    private static final class Entry {
        final int slot;
        int lives;
        int deployedRound;
        boolean grounded;
        boolean jumped;
        long hittableAt;

        Entry(int slot, int lives) {
            this.slot = slot;
            this.lives = lives;
        }
    }

    final GameSession session;
    final NexusApi api;
    final TntSettings settings;
    final FloorArena arena;
    final Powerups powers;

    private final GameMessages text;
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final Map<Projectile, Long> projectiles = new HashMap<>();
    private final Set<UUID> tripleShot = new HashSet<>();
    private final BlockVanishQueue<FloorArena.Tile> vanish = new BlockVanishQueue<>();
    private final Camping camping;
    private final TagRounds tags;
    private final Standings standings = new Standings();
    private final BreezeHazard breeze;
    private long tick;
    private long resetUntil;
    private boolean resetting;
    private boolean finished;

    TntMatch(GameSession session, NexusApi api, TntSettings settings, FloorArena arena) {
        this.session = session;
        this.api = api;
        this.settings = settings;
        this.arena = arena;
        text = new GameMessages(session.plugin());
        powers = new Powerups(settings.powers());
        camping = new Camping(settings.rules().campingTicks());
        tags = new TagRounds(settings.tag(), settings.seed());
        breeze = new BreezeHazard(arena, settings.breeze());
        api.status().metadata("map", "Procedural");
    }

    Phase waiting() {
        return new WaitingPhase(session, () -> this) {
            private boolean ready;

            @Override
            public void onTick(long ticks) {
                if (!ready) {
                    try {
                        ready = arena.buildTick();
                    } catch (RuntimeException error) {
                        session.plugin().getLogger().log(Level.SEVERE, "Could not build TNT Games arena", error);
                        text.broadcast("tntgames.arena-failed");
                        session.end(List.of());
                        return;
                    }
                }
                if (ready && ready() >= Math.max(2, minimum) && !api.status().drainRequested()) {
                    Phase waiting = this;
                    session.transition(new CountdownPhase(session, () -> waiting, () -> TntMatch.this) {
                        @Override
                        public void onTick(long countdownTicks) {
                            if (ready() < 2 || api.status().drainRequested()) {
                                session.transition(waiting);
                            } else {
                                super.onTick(countdownTicks);
                            }
                        }
                    });
                }
            }
        };
    }

    @Override public String id() { return "playing"; }
    @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }

    @Override
    public void onEnter() {
        for (var participant : session.alive()) {
            entries.put(participant.uuid(), new Entry(entries.size(), settings.rules().lives()));
            session.stat(participant.uuid(), "games_played", 1);
            modeStat(participant.uuid(), "games_played", 1);
        }
        if (mode() == TntMode.TNT_TAG && onlineEntrants().size() < 2) {
            beginReset();
        } else if (mode() == TntMode.TNT_TAG) {
            startTagRound();
        } else {
            session.alive().forEach(p -> p.player().ifPresent(player -> deploy(player, false)));
        }
        for (Player player : session.plugin().getServer().getOnlinePlayers()) {
            player.clearTitle();
            if (session.spectators().isSpectator(player)) player.teleport(arena.overlook());
        }
        text.broadcast("tntgames.start");
        onlineEntrants().forEach(player -> tell(player, "controls." + mode().id));
    }

    @Override
    public void onTick(long ticks) {
        tick = ticks;
        expireProjectiles();
        if (checkWinner()) return;
        if (mode() != TntMode.TNT_TAG && tick >= settings.rules().maxTicks()) {
            finish(List.of());
            return;
        }
        if (resetting) {
            if (arena.restoreTick() && tick >= resetUntil && onlineEntrants().size() >= 2) startTagRound();
            return;
        }
        vanish.expire(tick, this::breakFloor);
        for (Player player : onlineEntrants()) {
            if (!fighter(player)) continue;
            if (player.getY() < arena.voidY()) {
                fall(player);
            } else {
                contact(player, player.getLocation());
            }
        }
        if (checkWinner()) return;
        if (mode() == TntMode.TNT_TAG) {
            updateTagRound();
        } else if (mode() == TntMode.TNT_RUN) {
            breeze.tick(tick, onlineEntrants().stream().filter(this::fighter).toList());
        }
        if (!finished) standings.place(session.alive().size(), this::recordPlace);
    }

    @Override
    public void onExit() {
        breeze.close();
        clearProjectiles();
        vanish.clear();
    }

    TntMode mode() {
        return settings.mode();
    }

    long tick() {
        return tick;
    }

    private List<Player> onlineEntrants() {
        return session.alive().stream().filter(p -> p.state() == Participant.State.ALIVE)
            .flatMap(p -> p.player().stream()).toList();
    }

    boolean fighter(Player player) {
        return session.currentPhase() == this && !resetting && !finished && arena.world().equals(player.getWorld())
            && session.participant(player.getUniqueId()).filter(p -> p.state() == Participant.State.ALIVE).isPresent();
    }

    void joined(Player player) {
        if (session.currentPhase() != this) {
            prepareLobby(player);
        } else if (resetting) {
            stage(player);
        } else {
            var entry = entries.get(player.getUniqueId());
            boolean deploy = !arena.world().equals(player.getWorld()) || entry.deployedRound != tags.number();
            if (deploy) {
                deploy(player, mode() != TntMode.TNT_TAG);
            } else {
                player.setGameMode(GameMode.SURVIVAL);
                if (mode() == TntMode.TNT_TAG) updateCarrier(player);
            }
        }
    }

    private void prepareLobby(Player player) {
        player.setGameMode(GameMode.ADVENTURE);
        player.getInventory().clear();
    }

    private void deploy(Player player, boolean respawn) {
        UUID id = player.getUniqueId();
        var entry = entries.get(id);
        Location at = respawn ? arena.respawn(entry.slot, vanish) : arena.start(entry.slot);
        if (!deploy(player, at)) eliminate(id, EliminationCause.ENVIRONMENT);
    }

    private boolean deploy(Player player, Location at) {
        if (at == null || !player.teleport(at)) {
            return false;
        }
        UUID id = player.getUniqueId();
        var entry = entries.get(id);
        player.closeInventory();
        player.setGameMode(GameMode.SURVIVAL);
        player.setFallDistance(0);
        player.setVelocity(new Vector());
        player.setAllowFlight(false);
        player.setFireTicks(0);
        player.setWalkSpeed(0.2f);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        player.getInventory().clear();
        player.setFoodLevel(20);
        player.setSaturation(20);
        entry.grounded = false;
        entry.jumped = false;
        entry.deployedRound = tags.number();
        entry.hittableAt = tick;
        camping.reset(id, at.getX(), at.getZ(), tick);
        switch (mode()) {
            case TNT_RUN -> setWindStack(player);
            case TNT_TAG -> updateCarrier(player);
            case BOW_SPLEEF -> {
                var bow = new ItemStack(Material.BOW);
                bow.addUnsafeEnchantment(Enchantment.FLAME, 1);
                bow.addUnsafeEnchantment(Enchantment.INFINITY, 1);
                bow.editMeta(meta -> meta.setUnbreakable(true));
                player.getInventory().setItem(0, bow);
                player.getInventory().setItem(9, new ItemStack(Material.ARROW));
                player.getInventory().setItem(1, named(player, Material.BLAZE_POWDER, "power.triple-shot"));
                player.getInventory().setItem(2, named(player, Material.FEATHER, "power.repulsor"));
            }
            case SPLEEF -> {
                var shovel = new ItemStack(Material.DIAMOND_SHOVEL);
                shovel.editMeta(meta -> meta.setUnbreakable(true));
                player.getInventory().setItem(0, shovel);
                snowballs(player, settings.rules().snowballs());
            }
            case SPLEGG -> player.getInventory().setItem(0, named(player, Material.GOLDEN_HOE, "egg-launcher"));
            case PVP_RUN -> { }
        }
        return true;
    }

    private void stage(Player player) {
        player.setGameMode(GameMode.ADVENTURE);
        player.setAllowFlight(false);
        player.setFallDistance(0);
        player.setWalkSpeed(0.2f);
        player.getInventory().clear();
        player.teleport(arena.overlook());
    }

    void contact(Player player, Location at) {
        if (!fighter(player)) return;
        var tiles = arena.contacts(at);
        UUID id = player.getUniqueId();
        boolean overdue = camping.overdue(id, at.getX(), at.getZ(), tick);
        if (overdue) tiles.forEach(tile -> breakFloor(tile, id));
        if (mode().running()) {
            tiles.forEach(tile -> vanish.schedule(tile, id, tick + settings.rules().vanishTicks()));
            var entry = entries.get(id);
            if (tiles.isEmpty()) entry.jumped = false;
            else if (!entry.jumped) entry.grounded = true;
            boolean allowFlight = entry.grounded && powers.ready(id, Powerups.Power.DOUBLE_JUMP, tick);
            if (player.getAllowFlight() != allowFlight) player.setAllowFlight(allowFlight);
        }
    }

    boolean breakFloor(FloorArena.Tile tile, UUID by) {
        if (!arena.breakTile(tile)) return false;
        modeStat(by, "blocks_broken", 1);
        return true;
    }

    private void fall(Player player) {
        UUID id = player.getUniqueId();
        var entry = entries.get(id);
        if (mode() == TntMode.PVP_RUN && entry.lives > 1) {
            var location = player.getLocation();
            if (!deploy(player, arena.respawn(entry.slot, vanish))) {
                eliminate(id, EliminationCause.ENVIRONMENT);
                return;
            }
            entry.lives--;
            loseLife(player, location);
            tell(player, "lives", number("count", entry.lives));
        } else {
            eliminate(id, EliminationCause.ENVIRONMENT);
        }
    }

    private void loseLife(Player player, Location at) {
        UUID id = player.getUniqueId();
        session.stat(id, "deaths", 1);
        api.cosmetics().death(player, at);
        var attackers = session.consumeHitHistory(id);
        if (attackers.isEmpty()) return;
        UUID killer = attackers.getFirst();
        session.stat(killer, "kills", 1);
        attackers.subList(1, attackers.size()).forEach(assistant -> session.stat(assistant, "assists", 1));
        session.participant(killer).flatMap(Participant::player)
            .ifPresent(attacker -> api.cosmetics().kill(attacker, player, at, false));
    }

    void forceElimination(Player player) {
        if (fighter(player)) eliminate(player.getUniqueId(), EliminationCause.ENVIRONMENT);
    }

    private void eliminate(UUID id, EliminationCause cause) {
        session.participant(id).ifPresent(p -> session.eliminate(p, cause));
    }

    void eliminated(ParticipantEliminatedEvent event) {
        var victim = event.participant();
        if (!entries.containsKey(victim.uuid())) return;
        tags.remove(victim.uuid());
        tripleShot.remove(victim.uuid());
        standings.eliminated(victim.uuid());
        modeStat(victim.uuid(), "survived_seconds", tick / 20);
        victim.player().ifPresent(player -> {
            api.cosmetics().death(player, player.getLocation());
            event.killer().flatMap(Participant::player).ifPresent(killer -> api.cosmetics().kill(killer, player, player.getLocation(), true));
            player.getInventory().clear();
            player.setWalkSpeed(0.2f);
            if (!player.isDead()) player.teleport(arena.overlook());
        });
    }

    private boolean checkWinner() {
        var alive = session.alive();
        if (alive.size() > 1) return false;
        finish(List.copyOf(alive));
        return true;
    }

    private void finish(List<Participant> winners) {
        finished = true;
        var alive = session.alive();
        standings.place(alive.size(), this::recordPlace);
        for (var player : alive) {
            modeStat(player.uuid(), "survived_seconds", tick / 20);
            recordPlace(player.uuid(), 1);
        }
        for (var player : session.participants()) {
            if (!entries.containsKey(player.uuid())) continue;
            modeStat(player.uuid(), "deaths", player.stat("deaths"));
            for (String key : List.of("kills", "assists")) {
                if (player.stat(key) > 0) modeStat(player.uuid(), key, player.stat(key));
            }
        }
        winners.forEach(winner -> modeStat(winner.uuid(), "wins", 1));
        session.end(winners);
    }

    void ended(GameEndEvent event) {
        if (entries.isEmpty()) return;
        for (Player player : onlineEntrants()) stage(player);
        var winners = event.winners().stream().flatMap(p -> p.player().stream()).toList();
        if (!winners.isEmpty()) {
            int seconds = GameSettings.of(session).integer("game.recycle-seconds", 15, 0, 3600);
            api.cosmetics().victory(winners, Duration.ofSeconds(seconds));
        }
    }

    private void recordPlace(UUID id, int place) {
        modeStat(id, "placement", place);
        session.participant(id).flatMap(Participant::player).ifPresent(player -> tell(player, "placement", number("place", place)));
    }

    boolean pass(Player from, Player to) {
        if (!tags.pass(from.getUniqueId(), to.getUniqueId(), tick)) return false;
        updateCarrier(from);
        updateCarrier(to);
        modeStat(from.getUniqueId(), "tags", 1);
        text.broadcast("tntgames.tag-pass", unparsed("from", from.getName()), unparsed("to", to.getName()));
        return true;
    }

    private void startTagRound() {
        resetting = false;
        var players = onlineEntrants();
        tags.start(players.stream().map(Player::getUniqueId).toList(), tick);
        for (Player player : players) deploy(player, false);
        text.broadcast("tntgames.tag-start", number("round", tags.number()));
        showTagClock(players);
    }

    private void updateCarrier(Player player) {
        boolean holder = tags.tagged(player.getUniqueId());
        player.setWalkSpeed((float) (holder ? settings.tag().holderSpeed() : settings.tag().runnerSpeed()));
        player.getInventory().setHelmet(holder ? new ItemStack(Material.TNT) : null);
        player.getInventory().setItem(0, holder ? named(player, Material.TNT, "tag-bomb") : null);
        if (holder) tell(player, "tagged");
    }

    private void updateTagRound() {
        var due = tags.finishIfDue(tick);
        if (due == null) {
            if ((tags.deadline() - tick) % 20 == 0) showTagClock(onlineEntrants());
            return;
        }
        for (UUID id : due) {
            session.participant(id).ifPresent(p -> {
                if (p.player().filter(this::fighter).isPresent()) {
                    var at = p.player().orElseThrow().getLocation();
                    arena.world().spawnParticle(Particle.EXPLOSION, at, 6, 0.5, 0.5, 0.5);
                    arena.world().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 1, 1);
                }
                text.broadcast("tntgames.tag-explode", unparsed("player", p.name()));
                eliminate(id, EliminationCause.ENVIRONMENT);
            });
        }
        if (!checkWinner()) beginReset();
    }

    private void showTagClock(List<Player> players) {
        TagResolver seconds = number("seconds", Math.ceilDiv(tags.deadline() - tick, 20));
        for (Player player : players) {
            String key = tags.tagged(player.getUniqueId()) ? "tag-clock-holder" : "tag-clock-runner";
            player.sendActionBar(text.text(player, "tntgames." + key, seconds));
        }
    }

    private void beginReset() {
        resetting = true;
        resetUntil = tick + settings.tag().resetTicks();
        vanish.clear();
        clearProjectiles();
        onlineEntrants().forEach(this::stage);
        text.broadcast("tntgames.tag-reset");
    }

    void doubleJump(Player player) {
        UUID id = player.getUniqueId();
        if (!mode().running() || !entries.get(id).grounded
            || !power(player, Powerups.Power.DOUBLE_JUMP)) return;
        entries.get(id).grounded = false;
        entries.get(id).jumped = true;
        player.setAllowFlight(false);
        boost(player, powers.rule(Powerups.Power.DOUBLE_JUMP));
    }

    private void boost(Player player, Powerups.Rule rule) {
        var direction = player.getLocation().getDirection().setY(0);
        if (direction.lengthSquared() > 0.001) direction.normalize().multiply(rule.strength());
        player.setVelocity(direction.setY(rule.lift()));
    }

    void wind(Player player) {
        if (!power(player, Powerups.Power.WIND_CHARGE)) return;
        boost(player, powers.rule(Powerups.Power.WIND_CHARGE));
        player.getWorld().spawnParticle(Particle.GUST_EMITTER_SMALL, player.getLocation(), 1);
        player.playSound(player, Sound.ENTITY_WIND_CHARGE_WIND_BURST, 0.8f, 1);
        setWindStack(player);
    }

    void armTripleShot(Player player) {
        UUID id = player.getUniqueId();
        if (!powers.ready(id, Powerups.Power.TRIPLE_SHOT, tick)) {
            tell(player, "power-unavailable");
        } else if (tripleShot.add(id)) {
            tell(player, "triple-armed");
        }
    }

    boolean shootTriple(Player player) {
        return tripleShot.remove(player.getUniqueId()) && power(player, Powerups.Power.TRIPLE_SHOT);
    }

    void repulse(Player player) {
        var rule = powers.rule(Powerups.Power.REPULSOR);
        var at = player.getLocation();
        var targets = onlineEntrants().stream().filter(target -> target != player && fighter(target)
            && target.getLocation().distanceSquared(at) <= rule.radius() * rule.radius()).toList();
        if (targets.isEmpty()) {
            tell(player, "repulsor-empty");
        } else if (power(player, Powerups.Power.REPULSOR)) {
            for (var target : targets) push(player, target, rule.strength(), rule.lift());
        }
    }

    void push(Player from, Player to, double strength, double lift) {
        var entry = entries.get(to.getUniqueId());
        if (strength <= 0 || tick < entry.hittableAt) return;
        entry.hittableAt = tick + settings.rules().hitCooldown();
        BreezeHazard.push(to, from.getLocation(), strength, lift);
        session.recordKnockback(from, to);
    }

    private boolean power(Player player, Powerups.Power power) {
        if (powers.activate(player.getUniqueId(), power, tick)) {
            modeStat(player.getUniqueId(), "powerups_used", 1);
            return true;
        }
        tell(player, "power-unavailable");
        return false;
    }

    void projectileLaunched(Player shooter, Projectile projectile) {
        projectiles.put(projectile, tick + PROJECTILE_TTL);
        api.cosmetics().projectile(shooter, projectile);
    }

    boolean untrack(Projectile projectile) {
        return projectiles.remove(projectile) != null;
    }

    private void expireProjectiles() {
        projectiles.entrySet().removeIf(entry -> {
            var projectile = entry.getKey();
            if (!projectile.isValid()) return true;
            if (entry.getValue() > tick && projectile.getY() >= arena.voidY()) return false;
            projectile.remove();
            return true;
        });
    }

    private void clearProjectiles() {
        projectiles.keySet().forEach(Projectile::remove);
        projectiles.clear();
    }

    void snowballs(Player player, int gain) {
        if (gain == 0) return;
        var item = player.getInventory().getItem(SNOWBALL_SLOT);
        int total = Math.min(16, gain + (item == null ? 0 : item.getAmount()));
        player.getInventory().setItem(SNOWBALL_SLOT, new ItemStack(Material.SNOWBALL, total));
    }

    private void setWindStack(Player player) {
        int remaining = powers.remaining(player.getUniqueId(), Powerups.Power.WIND_CHARGE);
        var charge = named(player, Material.WIND_CHARGE, "power.wind-charge");
        charge.setAmount(remaining < 0 ? 1 : remaining);
        player.getInventory().setItem(WIND_SLOT, remaining == 0 ? null : charge);
    }

    private ItemStack named(Player player, Material material, String key) {
        var item = new ItemStack(material);
        item.editMeta(meta -> meta.customName(text.text(player, "tntgames." + key)));
        return item;
    }

    private void tell(Player player, String key, TagResolver... tags) {
        player.sendActionBar(text.text(player, "tntgames." + key, tags));
    }

    private void modeStat(UUID player, String key, long delta) {
        session.stat(player, mode().id + "_" + key, delta);
    }

    private static TagResolver number(String name, long value) {
        return unparsed(name, Long.toString(value));
    }

    void close(Location lobby) {
        onExit();
        arena.close(lobby);
    }
}
