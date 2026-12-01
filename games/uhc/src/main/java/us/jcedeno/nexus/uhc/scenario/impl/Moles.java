package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.event.GameStartEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;

/** Assigns secret alternate teams without changing public rosters, tab colors or backpacks. */
public final class Moles extends Rule {
    private final Map<UUID, Integer> factions = new HashMap<>();
    private final Set<UUID> claimed = new HashSet<>();
    private final Set<UUID> informed = new HashSet<>();

    public Moles() {
        super("moles", "Moles", Material.IRON_SWORD,
                "Each team of two or more hides a betrayer. Moles have separate allies, chat, kits and victory conditions. Team damage is on.");
    }

    @Override public boolean lobbyOnly() { return true; }

    @EventHandler
    public void distribute(GameStartEvent event) {
        if (event.session() != context.session()) return;
        var teams = context.session().teams();
        assign(teams.teams().stream().map(Team::members).toList(), teams.teamSize(), RandomGenerator.getDefault());
        context.text().broadcast("moles.assigned");
        factions.keySet().forEach(id -> context.session().participant(id).flatMap(Participant::player)
                .ifPresent(this::notifyMole));
    }

    @EventHandler
    public void ready(UhcPlayerReadyEvent event) {
        if (event.match() == context && mole(event.player().getUniqueId())) notifyMole(event.player());
    }

    private void notifyMole(Player player) {
        if (informed.add(player.getUniqueId())) context.text().send(player, "moles.reveal");
    }

    void assign(List<Set<UUID>> teams, int factionSize, RandomGenerator random) {
        var candidates = new ArrayList<UUID>();
        for (Set<UUID> team : teams) {
            if (team.size() < 2) continue;
            var players = List.copyOf(team);
            candidates.add(players.get(random.nextInt(players.size())));
        }
        for (int i = 0; i < candidates.size(); i++) {
            int other = random.nextInt(i, candidates.size());
            factions.put(candidates.get(other), i / factionSize + 1);
            candidates.set(other, candidates.get(i));
        }
    }

    /** Whether this match has hidden factions, which turns public team damage on. */
    public boolean assigned() { return !factions.isEmpty(); }

    /** Whether this player fights for a hidden team. */
    public boolean mole(UUID player) { return factions.containsKey(player); }

    /** A secret side key for end-of-match scoring, or null for an ordinary participant. */
    public String side(UUID player) {
        Integer faction = factions.get(player);
        return faction == null ? null : "mole:" + faction;
    }

    /** Whether these two players belong to the same hidden team. */
    public boolean allies(UUID attacker, UUID target) {
        Integer faction = factions.get(attacker);
        return faction != null && faction.equals(factions.get(target));
    }

    /** Shows private allies only to a living mole. */
    public void reveal(Player player) {
        requireMole(player);
        UUID id = player.getUniqueId();
        String names = context.session().participants().stream().filter(p -> allies(id, p.uuid()))
                .map(Participant::name).sorted().collect(java.util.stream.Collectors.joining(", "));
        context.text().send(player, "moles.allies", "names", names);
    }

    /** Delivers a private message only to online, living members of the sender's hidden team. */
    public void chat(Player player, Component body) {
        requireMole(player);
        context.session().alive().stream().filter(participant -> allies(player.getUniqueId(), participant.uuid()))
                .flatMap(participant -> participant.player().stream())
                .forEach(ally -> context.text().send(ally, "moles.chat", "player", player.getName(), "message", body));
    }

    /** Grants the configurable kit once per match, including after a reconnect or restart. */
    public void claim(Player player) {
        requireMole(player);
        if (!claimed.add(player.getUniqueId())) throw new IllegalArgumentException("You already claimed your mole kit");
        give(player, ItemStack.of(Material.GOLDEN_APPLE, integer("kit-golden-apples", 1, 1, 16)));
        give(player, ItemStack.of(Material.ARROW, integer("kit-arrows", 16, 1, 64)));
        give(player, ItemStack.of(Material.COOKED_BEEF, integer("kit-food", 8, 1, 64)));
        context.text().send(player, "moles.claimed");
    }

    private void requireMole(Player player) {
        if (!playing(player) || !mole(player.getUniqueId())) throw new IllegalArgumentException("Mole controls are unavailable");
    }

    @Override public Map<String, String> snapshot() {
        var saved = new HashMap<String, String>();
        factions.forEach((id, faction) -> saved.put(id.toString(), claimed.contains(id) ? "-" + faction : faction.toString()));
        return saved;
    }

    @Override public void restore(Map<String, String> state) {
        state.forEach((id, value) -> {
            UUID player = UUID.fromString(id);
            int faction = Integer.parseInt(value);
            factions.put(player, Math.abs(faction));
            if (faction < 0) claimed.add(player);
        });
    }

    @Override void stop() {
        factions.clear();
        claimed.clear();
        informed.clear();
    }
}
