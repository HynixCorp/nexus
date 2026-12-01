package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.game.participant.Participant;

/** One king per team has extra hearts and powers. Losing the king weakens the team. */
final class Kings extends PlayerBonuses {
    Kings() {
        super("kings", "Kings", Material.GOLDEN_HELMET, "One king per team has extra hearts and powers. Losing the king weakens the team.", "superheroes");
    }

    private final Map<String, UUID> kings = new HashMap<>();

    @Override void refresh(Player player) {
        var team = context.session().teams().teamOf(player.getUniqueId());
        UUID king = team.map(group -> kings.compute(group.id(), (ignored, previous) -> {
            if (previous != null && group.members().contains(previous)) return previous;
            var members = context.session().alive().stream().map(Participant::uuid)
                    .filter(group.members()::contains).toList();
            return members.isEmpty() ? player.getUniqueId() : members.get(ThreadLocalRandom.current().nextInt(members.size()));
        })).orElse(player.getUniqueId());
        if (!king.equals(player.getUniqueId())) {
            clearLeadership(player);
            return;
        }
        health(player, number("extra-health", 20, 1, 100));
        effect(player, PotionEffectType.STRENGTH, 0, 60);
        effect(player, PotionEffectType.RESISTANCE, 0, 60);
        effect(player, PotionEffectType.HASTE, 0, 60);
    }

    @EventHandler(ignoreCancelled = true)
    public void death(UhcDeathLootEvent event) {
        if (!deathInMatch(event)) return;
        UUID victim = event.victim().uuid();
        context.session().teams().teamOf(victim).filter(team -> victim.equals(kings.get(team.id())))
                .ifPresent(team -> team.members().stream().filter(id -> !id.equals(victim)).map(Bukkit::getPlayer)
                        .filter(this::playing).forEach(player -> {
                            effect(player, PotionEffectType.POISON, 0, 20 * integer("poison-seconds", 15, 1, 180));
                            effect(player, PotionEffectType.WEAKNESS, 0, 20 * integer("weakness-seconds", 180, 1, 600));
                        }));
    }

    @Override public Map<String, String> snapshot() {
        var state = new HashMap<String, String>();
        kings.forEach((team, king) -> state.put(team, king.toString()));
        return state;
    }

    @Override public void restore(Map<String, String> state) {
        state.forEach((team, king) -> kings.put(team, UUID.fromString(king)));
    }

    @Override void stop() { super.stop(); kings.clear(); }
}
