package us.jcedeno.nexus.duels;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.MatchResultOutbox;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.assignment.TournamentRoster;
import us.jcedeno.nexus.proto.v1.GameState;

/** Server-thread coordinator. Each match owns its slot, clock, fighters and result. */
final class Duels implements AutoCloseable {
    private record Challenge(UUID sender, DuelRules.Kit kit, int bestOf, long expires) {}
    private record Waiting(List<UUID> party, Set<UUID> confirmed, boolean official, long expires) {}
    private record Finished(DuelMatch match, Set<UUID> agreed, long expires) {}

    final Plugin plugin;
    final DuelRules rules;
    final DuelText text;
    final HotbarLayouts layouts;
    final ArenaPool arenas;
    private final NexusApi api;
    private final Location lobby;
    private final Clock clock;
    private final TournamentRoster tournament;
    private boolean tournamentPlayed;
    private final Map<UUID, DuelMatch> membership = new HashMap<>();
    private final Map<ArenaPool.Arena, DuelMatch> matches = new LinkedHashMap<>();
    private final Map<UUID, Challenge> challenges = new HashMap<>();
    private final Map<String, Waiting> waiting = new LinkedHashMap<>();
    private final Map<String, Long> consumed = new HashMap<>();
    private final Map<UUID, Finished> recent = new HashMap<>();
    private final Set<MatchResultOutbox> deliveries = new HashSet<>();
    private final Set<UUID> internalTeleport = new HashSet<>();
    private volatile Map<UUID, UUID> chatRooms = Map.of();
    private long tick;

    Duels(Plugin plugin, NexusApi api, DuelRules rules, World world, Location lobby, Clock clock, HotbarLayouts layouts) {
        this.plugin = plugin;
        this.api = api;
        this.rules = rules;
        this.lobby = lobby;
        this.clock = clock;
        tournament = new TournamentRoster(api.context());
        text = new DuelText(plugin);
        this.layouts = layouts;
        arenas = new ArenaPool(plugin, world, rules);
    }

    UUID id(Player player) { return player.getUniqueId(); }
    Player player(UUID id) { return plugin.getServer().getPlayer(id); }
    DuelMatch match(Player player) { return membership.get(id(player)); }
    DuelMatch match(Location location) { return matches.get(arenas.at(location)); }
    boolean active(Player player) {
        DuelMatch match = match(player);
        return match != null && match.active(id(player)) && match.arena.contains(player.getLocation());
    }
    boolean teleports(Player player) { return internalTeleport.contains(id(player)); }
    boolean hears(Player source, Player viewer) {
        var rooms = chatRooms;
        return Objects.equals(rooms.get(id(source)), rooms.get(id(viewer)));
    }

    void join(Player player) {
        toLobby(player);
        refreshVisibility();
        text.tell(player, "welcome", "kit", rules.featured(clock.instant()).id());
    }

    void quit(Player player) {
        UUID id = id(player);
        tournament.disconnected(id);
        layouts.quit(id);
        challenges.remove(id);
        challenges.values().removeIf(challenge -> challenge.sender().equals(id));
        waiting.values().removeIf(group -> !group.official() && group.party().contains(id));
        waiting.values().forEach(group -> group.confirmed().remove(id));
        detach(player, false);
    }

    void arrive(Arrival arrival) {
        if (!tournament.confirm(arrival) || consumed.containsKey(arrival.ticketId()) || memberUnavailable(arrival.recipient())) return;
        if (arrival.party().size() > 2) {
            Player player = player(arrival.recipient());
            if (player != null) text.tell(player, "party-size");
            return;
        }
        waiting.entrySet().removeIf(entry -> !entry.getKey().equals(arrival.ticketId())
            && entry.getValue().party().contains(arrival.recipient()));
        var group = waiting.computeIfAbsent(arrival.ticketId(), ignored -> new Waiting(arrival.party(), new HashSet<>(),
            true, tick + rules.arrivalLifetime()));
        if (group.party().equals(arrival.party()) && group.confirmed().add(arrival.recipient())) {
            Player player = player(arrival.recipient());
            if (player != null) text.tell(player, "queued", "size", group.party().size());
        }
    }

    void queue(Player player) {
        if (tournament.configured()) {
            text.tell(player, "busy");
            return;
        }
        if (match(player) != null || waiting.values().stream().anyMatch(group -> group.party().contains(id(player)))) {
            text.tell(player, "busy");
            return;
        }
        var id = id(player);
        waiting.put("local:" + id, new Waiting(List.of(id), new HashSet<>(Set.of(id)), false, Long.MAX_VALUE));
        text.tell(player, "queued", "size", 1);
    }

    private void pair() {
        if (tournamentPlayed || !tournament.ready()) return;
        var available = new ArrayList<>(waiting.entrySet());
        for (var first : available) {
            var group = first.getValue();
            if (!ready(group) || !waiting.containsKey(first.getKey())) continue;
            var second = available.stream().filter(entry -> !entry.getKey().equals(first.getKey())
                && waiting.containsKey(entry.getKey()) && entry.getValue().official() == group.official()
                && entry.getValue().party().size() == group.party().size() && ready(entry.getValue())).findFirst().orElse(null);
            if (second == null) continue;
            boolean ranked = group.official() && rules.mode().equals("ranked");
            var kit = rules.featured(clock.instant());
            if (!start(group.party(), second.getValue().party(), kit, kit.bestOf(), ranked)) return;
            for (String key : List.of(first.getKey(), second.getKey())) {
                waiting.remove(key);
                if (group.official()) consumed.put(key, tick + rules.arrivalLifetime() * 2L);
            }
        }
    }

    private boolean ready(Waiting group) {
        return group.confirmed().size() == group.party().size() && group.party().stream().noneMatch(this::memberUnavailable);
    }

    private boolean memberUnavailable(UUID id) {
        return player(id) == null || membership.containsKey(id);
    }

    void challenge(Player from, Player to, DuelRules.Kit kit, int bestOf) {
        if (tournament.configured()) {
            text.tell(from, "busy");
            return;
        }
        if (from.equals(to) || match(from) != null || match(to) != null
            || officialWaiting(id(from)) || officialWaiting(id(to))) {
            text.tell(from, "busy");
            return;
        }
        var previous = challenges.get(id(to));
        if (previous != null && previous.sender().equals(id(from)) && previous.expires() > tick) {
            text.tell(from, "already-challenged");
            return;
        }
        challenges.put(id(to), new Challenge(id(from), kit, bestOf, tick + rules.challengeLifetime()));
        text.tell(from, "challenge-sent", "player", to.getName());
        to.sendMessage(text.text(to, "challenge-offer", "player", from.getName(), "kit", kit.id(), "rounds", bestOf)
            .clickEvent(ClickEvent.runCommand("/duel accept " + from.getName())));
    }

    void accept(Player target, Player sender) {
        var challenge = challenges.get(id(target));
        if (challenge == null || challenge.expires() <= tick || !challenge.sender().equals(id(sender))) {
            text.tell(target, "challenge-missing");
            return;
        }
        if (officialWaiting(id(target)) || officialWaiting(id(sender))) {
            text.tell(target, "busy");
            return;
        }
        if (start(List.of(id(sender)), List.of(id(target)), challenge.kit(), challenge.bestOf(), false)) {
            challenges.remove(id(target));
        } else text.tell(target, "busy");
    }

    private boolean officialWaiting(UUID id) {
        return waiting.values().stream().anyMatch(group -> group.official() && group.party().contains(id));
    }

    private boolean start(List<UUID> first, List<UUID> second, DuelRules.Kit kit, int bestOf, boolean ranked) {
        if (api.status().drainRequested()) return false;
        var participants = new LinkedHashSet<>(first);
        participants.addAll(second);
        if (participants.size() != first.size() + second.size() || participants.stream().anyMatch(this::memberUnavailable))
            return false;
        var arena = arenas.reserve(kit);
        if (arena == null) return false;
        var match = new DuelMatch(arena, kit, rules.mutator(clock.instant(), ranked), ranked, bestOf,
            fighters(first), fighters(second));
        matches.put(arena, match);
        participants.forEach(id -> {
            membership.put(id, match);
            challenges.remove(id);
            recent.remove(id);
        });
        challenges.values().removeIf(challenge -> participants.contains(challenge.sender()));
        waiting.values().removeIf(group -> group.party().stream().anyMatch(participants::contains));
        refreshVisibility();
        return true;
    }

    private List<DuelMatch.Fighter> fighters(List<UUID> party) {
        return party.stream().map(this::player).map(DuelMatch.Fighter::of).toList();
    }

    void spectate(Player viewer, Player target) {
        if (tournament.configured() && tournament.plays(id(viewer))) {
            text.tell(viewer, "spectate-unavailable");
            return;
        }
        var match = match(target);
        if (match == null || match.phase == DuelMatch.Phase.PREPARING || match.phase == DuelMatch.Phase.ENDING
            || match(viewer) != null || officialWaiting(id(viewer))) {
            text.tell(viewer, "spectate-unavailable");
            return;
        }
        waiting.values().removeIf(group -> group.party().contains(id(viewer)));
        match.viewers.add(id(viewer));
        membership.put(id(viewer), match);
        observer(viewer, match);
        refreshVisibility();
        text.tell(viewer, "spectating", "player", target.getName());
    }

    void leave(Player player) {
        waiting.values().removeIf(group -> group.party().contains(id(player)));
        if (match(player) == null) {
            text.tell(player, "left-queue");
            return;
        }
        detach(player, true);
    }

    private void detach(Player player, boolean returning) {
        UUID id = id(player);
        DuelMatch match = membership.remove(id);
        if (match == null) return;
        match.viewers.remove(id);
        if (match.side(id) >= 0 && match.phase != DuelMatch.Phase.ENDING) {
            if (match.started < 0) {
                say(match, "aborted");
                retire(match);
            } else {
                match.snapshots.putIfAbsent(id, InventoryView.Snapshot.take(player, player.getHealth()));
                match.winner = 1 - match.side(id);
                finish(match);
            }
        }
        if (returning) toLobby(player);
        else clearPlayer(player);
        refreshVisibility();
    }

    void rematch(Player player) {
        if (tournament.configured()) {
            text.tell(player, "busy");
            return;
        }
        Finished result = recent.get(id(player));
        if (result == null || result.match().side(id(player)) < 0 || result.expires() <= tick) {
            text.tell(player, "no-result");
            return;
        }
        if (match(player) != null) {
            text.tell(player, "celebration-active");
            return;
        }
        result.agreed().add(id(player));
        text.tell(player, "rematch-ready");
        var match = result.match();
        if (!result.agreed().containsAll(match.scores.keySet())) return;
        var first = match.sides.getFirst().stream().map(DuelMatch.Fighter::id).toList();
        var second = match.sides.getLast().stream().map(DuelMatch.Fighter::id).toList();
        if (match.scores.keySet().stream().anyMatch(this::officialWaiting) || !start(first, second, match.kit, match.bestOf, false))
            text.tell(player, "busy");
    }

    void inventory(Player viewer, String name) {
        Finished result = recent.get(id(viewer));
        if (result == null || result.expires() <= tick
            || match(viewer) != null && match(viewer) != result.match()) {
            text.tell(viewer, "no-result");
            return;
        }
        var snapshot = result.match().snapshots.values().stream()
            .filter(entry -> entry.name().equalsIgnoreCase(name)).findFirst().orElse(null);
        if (snapshot == null) text.tell(viewer, "no-result");
        else viewer.openInventory(new InventoryView.Holder(snapshot, viewer, text).getInventory());
    }

    void tick() {
        tick++;
        arenas.tick();
        for (DuelMatch match : List.copyOf(matches.values())) advance(match);
        if (tick % 10 != 0) return;
        waiting.entrySet().removeIf(entry -> {
            var group = entry.getValue();
            if (group.expires() > tick || ready(group)) return false;
            group.confirmed().stream().map(this::player).filter(Objects::nonNull)
                .forEach(player -> text.tell(player, "arrival-expired"));
            return true;
        });
        consumed.values().removeIf(expiry -> expiry <= tick);
        challenges.values().removeIf(challenge -> challenge.expires() <= tick);
        recent.values().removeIf(result -> result.expires() <= tick);
        if (!api.status().drainRequested()) pair();
        if (tournament.configured() && tick % 20 == 0) seatTournamentViewers();
        int open = Math.max(0, Math.min(api.context().maxPlayers() - plugin.getServer().getOnlinePlayers().size(),
            4 * arenas.available()));
        api.status().gameState(open == 0 && !matches.isEmpty() ? GameState.GAME_STATE_IN_GAME : GameState.GAME_STATE_WAITING);
        api.status().openSlots(open);
        api.status().metadata("duels.active", Integer.toString(matches.size()));
    }

    private void seatTournamentViewers() {
        if (matches.isEmpty()) return;
        var match = matches.values().iterator().next();
        if (match.phase == DuelMatch.Phase.PREPARING || match.phase == DuelMatch.Phase.ENDING) return;
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            if (tournament.plays(id(viewer)) || membership.containsKey(id(viewer))) continue;
            match.viewers.add(id(viewer));
            membership.put(id(viewer), match);
            observer(viewer, match);
        }
        refreshVisibility();
    }

    private void advance(DuelMatch match) {
        match.arena.containEntities();
        switch (match.phase) {
            case PREPARING -> {
                if (match.arena.failed()) {
                    say(match, "aborted");
                    retire(match);
                } else if (match.arena.ready()) prepare(match);
            }
            case COUNTDOWN -> {
                if (tick >= match.deadline) {
                    match.phase = DuelMatch.Phase.FIGHTING;
                    if (match.started < 0) match.started = tick;
                    match.deadline = tick + match.kit.timeLimit();
                    title(match, "fight", "kit", match.kit.id());
                } else if ((match.deadline - tick) % 20 == 0) {
                    title(match, "countdown", "seconds", (match.deadline - tick) / 20);
                }
            }
            case FIGHTING -> {
                int a = match.aliveCount(0), b = match.aliveCount(1);
                if (a == 0 || b == 0) endRound(match, Integer.compare(a, b));
                else if (match.kit.objective() == DuelRules.Objective.HITS
                    && Math.max(match.roundHits(0), match.roundHits(1)) >= match.kit.hitsToWin())
                    endRound(match, Integer.compare(match.roundHits(0), match.roundHits(1)));
                else if (tick >= match.deadline) endRound(match, timeout(match, a, b));
            }
            case BETWEEN -> { if (match.arena.ready() && tick >= match.deadline) prepare(match); }
            case ENDING -> { if (tick >= match.deadline) retire(match); }
        }
    }

    private int timeout(DuelMatch match, int a, int b) {
        if (match.kit.objective() != DuelRules.Objective.ELIMINATION)
            return Integer.compare(match.roundHits(0), match.roundHits(1));
        if (a != b) return Integer.compare(a, b);
        return Double.compare(health(match, 0), health(match, 1));
    }

    private double health(DuelMatch match, int side) {
        return match.sides.get(side).stream().filter(fighter -> match.alive.contains(fighter.id()))
            .map(fighter -> player(fighter.id())).filter(Objects::nonNull)
            .mapToDouble(player -> player.getHealth() + player.getAbsorptionAmount()).sum();
    }

    private void prepare(DuelMatch match) {
        match.prepare();
        match.phase = DuelMatch.Phase.COUNTDOWN;
        match.deadline = tick + rules.countdown();
        for (int side = 0; side < 2; side++) {
            var team = match.sides.get(side);
            for (int index = 0; index < team.size(); index++) {
                Player player = player(team.get(index).id());
                if (player == null || !move(player, match.arena.spawn(side, index, team.size()))) {
                    say(match, "aborted");
                    retire(match);
                    return;
                }
                equip(player, match);
            }
        }
        title(match, "countdown", "seconds", rules.countdown() / 20);
        say(match, "round-start", "number", match.played + 1, "rounds", match.bestOf,
            "kit", match.kit.id(), "mode", match.ranked ? "ranked" : "casual");
        if (!match.mutator.equals(DuelRules.Mutator.NONE)) say(match, "mutator");
        refreshVisibility();
    }

    private void equip(Player player, DuelMatch match) {
        clearPlayer(player);
        player.setGameMode(GameMode.SURVIVAL);
        var kit = match.kit;
        var inventory = player.getInventory();
        var hotbar = match.hotbars.computeIfAbsent(id(player), id -> layouts.order(id, kit.id()));
        inventory.setStorageContents(HotbarLayouts.arrange(hotbar, kit.loadout()));
        if (!kit.armor().isEmpty()) inventory.setArmorContents(kit.armor().stream().map(ItemStack::of).toArray(ItemStack[]::new));
        if (!kit.offhand().isAir()) inventory.setItemInOffHand(ItemStack.of(kit.offhand()));
        if (match.mutator.charges() > 0) {
            var charges = ItemStack.of(Material.WIND_CHARGE, match.mutator.charges());
            if (!inventory.addItem(charges).isEmpty() && inventory.getItemInOffHand().getType().isAir()) {
                inventory.setItemInOffHand(charges);
            }
        }
        player.setMaximumNoDamageTicks(kit.hitDelay());
        setAttribute(player, Attribute.ATTACK_SPEED, kit.attackSpeed());
        var gravity = player.getAttribute(Attribute.GRAVITY);
        if (gravity != null) gravity.setBaseValue(Attribute.GRAVITY.getDefaultValue() * match.mutator.gravity());
    }

    void hit(DuelMatch match, UUID source, UUID target) { match.hit(source, target, tick, rules.comboWindow()); }

    Location respawn(Player player) {
        DuelMatch match = match(player);
        return match == null || !match.arena.ready() ? lobby : match.arena.gallery();
    }

    boolean canTag(DuelMatch match, UUID target) {
        var score = match.scores.get(target);
        if (tick - score.lastTag < match.kit.hitDelay()) return false;
        score.lastTag = tick;
        return true;
    }

    void scheduleElimination(Player player, DuelMatch expected) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (match(player) == expected) eliminate(player, null);
        });
    }

    void eliminate(Player victim, UUID killer) {
        var match = match(victim);
        if (match == null || !match.active(id(victim))) return;
        if (killer == null) {
            var score = match.scores.get(id(victim));
            if (tick - score.lastDamaged <= rules.killCredit()) killer = score.lastAttacker;
        }
        match.snapshots.put(id(victim), InventoryView.Snapshot.take(victim, 0));
        match.eliminate(id(victim), killer);
        var position = victim.getLocation();
        var hooks = api.cosmetics();
        Player credited = killer == null ? null : player(killer);
        int killerSide = credited == null ? -1 : match.side(killer);
        if (killerSide >= 0 && killerSide != match.side(id(victim))) {
            hooks.kill(credited, victim, position, match.aliveCount(match.side(id(victim))) == 0
                && (match.played + 1 == match.bestOf || match.rounds[killerSide] == match.bestOf / 2));
        }
        hooks.death(victim, position);
        observer(victim, match);
        refreshVisibility();
        say(match, "eliminated", "player", victim.getName());
    }

    private void endRound(DuelMatch match, int comparison) {
        int winner = comparison == 0 ? -1 : comparison > 0 ? 0 : 1;
        snapshot(match);
        boolean complete = match.scoreRound(winner);
        say(match, "round-score", "a", match.rounds[0], "b", match.rounds[1]);
        if (complete) {
            finish(match);
        } else {
            match.phase = DuelMatch.Phase.BETWEEN;
            match.deadline = tick + rules.roundBreak();
            online(match.viewers).forEach(viewer -> observer(viewer, match));
            match.arena.reset();
            refreshVisibility();
        }
    }

    private void snapshot(DuelMatch match) {
        for (var fighter : match.fighters()) {
            Player player = player(fighter.id());
            if (player != null) match.snapshots.computeIfAbsent(fighter.id(), ignored -> InventoryView.Snapshot.take(player, player.getHealth()));
        }
    }

    private void finish(DuelMatch match) {
        tournamentPlayed = tournament.configured();
        snapshot(match);
        match.phase = DuelMatch.Phase.ENDING;
        match.deadline = tick + rules.celebration();
        match.arena.purgeEntities();
        var result = new Finished(match, new HashSet<>(), tick + rules.viewerLifetime());
        var winners = match.winner < 0 ? List.<DuelMatch.Fighter>of() : match.sides.get(match.winner);
        String names = winners.stream().map(DuelMatch.Fighter::name).collect(Collectors.joining(" & "));
        title(match, winners.isEmpty() ? "draw" : "winner", "players", names);
        api.cosmetics().victory(online(winners.stream().map(DuelMatch.Fighter::id).toList()),
            Duration.ofMillis(50L * rules.celebration()));
        for (Player viewer : online(match.viewers)) {
            recent.put(id(viewer), result);
            for (var fighter : match.fighters()) {
                var score = match.scores.get(fighter.id());
                viewer.sendMessage(text.text(viewer, "summary", "player", fighter.name(), "hits", score.hits,
                    "combo", score.longestCombo, "potions", score.potions,
                    "accuracy", score.launches == 0 ? "–" : (100 * score.landed / score.launches) + "%")
                    .clickEvent(ClickEvent.runCommand("/duel inventory " + fighter.name())));
            }
        }
        var payload = match.result(tick);
        var outbox = new MatchResultOutbox(plugin, api.status(), rules.resultFlush());
        deliveries.add(outbox);
        outbox.submit(payload);
        outbox.flush(() -> deliveries.remove(outbox));
        plugin.getLogger().info("Duels result " + match.id + " mode=" + payload.getMode() + " participants="
            + match.fighters().stream().map(DuelMatch.Fighter::name).toList() + " winners="
            + winners.stream().map(DuelMatch.Fighter::name).toList());
    }

    private void retire(DuelMatch match) {
        matches.remove(match.arena);
        for (Player viewer : online(match.viewers)) {
            membership.remove(id(viewer), match);
            toLobby(viewer);
            if (match.side(id(viewer)) >= 0 && match.phase == DuelMatch.Phase.ENDING)
                viewer.sendMessage(text.text(viewer, "rematch").clickEvent(ClickEvent.runCommand("/duel rematch")));
        }
        match.viewers.forEach(id -> membership.remove(id, match));
        match.arena.release();
        refreshVisibility();
    }

    void projectile(Player shooter, org.bukkit.entity.Projectile projectile) {
        var match = match(shooter);
        if (match == null || match.projectiles.putIfAbsent(projectile.getUniqueId(), id(shooter)) != null) return;
        match.arena.track(projectile);
        if (projectile instanceof org.bukkit.entity.AbstractArrow || projectile instanceof org.bukkit.entity.AbstractWindCharge) {
            match.rangedProjectiles.add(projectile.getUniqueId());
            match.scores.get(id(shooter)).launches++;
        }
        if (projectile instanceof org.bukkit.entity.ThrownPotion) match.scores.get(id(shooter)).potions++;
        api.cosmetics().projectile(shooter, projectile);
    }

    private void observer(Player player, DuelMatch match) {
        player.setGameMode(GameMode.SPECTATOR);
        player.setSpectatorTarget(null);
        move(player, match.arena.gallery());
        player.setVelocity(new org.bukkit.util.Vector());
    }

    private void toLobby(Player player) {
        clearPlayer(player);
        player.setGameMode(GameMode.ADVENTURE);
        move(player, lobby);
    }

    private boolean move(Player player, Location destination) {
        UUID id = id(player);
        internalTeleport.add(id);
        try {
            return player.teleport(destination);
        } finally {
            internalTeleport.remove(id);
        }
    }

    private static void clearPlayer(Player player) {
        player.closeInventory();
        player.getInventory().clear();
        player.getInventory().setHeldItemSlot(0);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        var health = player.getAttribute(Attribute.MAX_HEALTH);
        if (!player.isDead() && health != null) player.setHealth(health.getValue());
        player.setAbsorptionAmount(0);
        player.setFoodLevel(20);
        player.setSaturation(5);
        player.setExhaustion(0);
        player.setFireTicks(0);
        player.setFreezeTicks(0);
        player.setFallDistance(0);
        player.setNoDamageTicks(0);
        player.setExp(0);
        player.setLevel(0);
        player.setVelocity(new org.bukkit.util.Vector());
        player.setMaximumNoDamageTicks(20);
        resetAttribute(player, Attribute.ATTACK_SPEED);
        resetAttribute(player, Attribute.GRAVITY);
    }

    private static void setAttribute(Player player, Attribute type, double value) {
        var attribute = player.getAttribute(type);
        if (attribute != null) attribute.setBaseValue(value);
    }

    private static void resetAttribute(Player player, Attribute type) {
        var attribute = player.getAttribute(type);
        if (attribute != null) attribute.setBaseValue(type.getDefaultValue());
    }

    private List<Player> online(Collection<UUID> ids) { return ids.stream().map(this::player).filter(Objects::nonNull).toList(); }

    private void refreshVisibility() {
        var rooms = new HashMap<UUID, UUID>();
        membership.forEach((uuid, match) -> rooms.put(uuid, match.id));
        chatRooms = Map.copyOf(rooms);
        var online = plugin.getServer().getOnlinePlayers();
        for (Player viewer : online) for (Player target : online) {
            if (viewer.equals(target)) continue;
            var local = match(viewer);
            boolean sees = local == match(target)
                && (local == null || viewer.getGameMode() == GameMode.SPECTATOR || target.getGameMode() != GameMode.SPECTATOR);
            if (sees) viewer.showPlayer(plugin, target);
            else viewer.hidePlayer(plugin, target);
        }
    }

    private void say(DuelMatch match, String key, Object... values) {
        online(match.viewers).forEach(viewer -> text.tell(viewer, key, values));
    }

    private void title(DuelMatch match, String key, Object... values) {
        online(match.viewers).forEach(viewer -> viewer.showTitle(Title.title(
            text.text(viewer, key, values), net.kyori.adventure.text.Component.empty(),
            Title.Times.times(Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150)))));
    }

    @Override public void close() {
        for (DuelMatch match : List.copyOf(matches.values())) retire(match);
        deliveries.forEach(delivery -> delivery.logPending("Duels disabled with an undelivered result"));
        arenas.close();
    }
}
