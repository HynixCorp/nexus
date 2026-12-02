package us.jcedeno.nexus.lifesteal;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import static us.jcedeno.nexus.lifesteal.LifestealPlugin.arg;

final class RealmCommands {
    private static final List<String> STATS = List.of("kills", "deaths", "hearts_gained", "hearts_lost",
        "eliminations", "revives", "games_played");
    private final LifestealPlugin game;
    RealmCommands(LifestealPlugin game) { this.game = game; }

    void run(Player p, String[] args) {
        if (!game.ready()) { game.tell(p, "loading"); return; }
        var season = game.season;
        String op = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        UUID target = args.length < 2 ? null : season.lookup(args[1]);
        switch (op) {
            case "status" -> {
                String phase = game.live() ? "live" : game.now() < season.starts ? "waiting" : "closed";
                game.tell(p, "status", arg("season", season.id), arg("n", game.member(p) == null ? 0 : game.member(p).hearts),
                    net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component("phase", game.text(p, "phase-"+phase)),
                    arg("start", Instant.ofEpochMilli(season.starts)), arg("end", Instant.ofEpochMilli(season.ends)));
            }
            case "stats" -> {
                var m = args.length < 2 ? game.member(p) : season.members.get(target);
                if (m == null) { game.tell(p, "invalid"); return; }
                game.tell(p, "stats", arg("name", m.name), arg("value", STATS.stream().map(k -> k + "=" + m.stat(k)).collect(Collectors.joining(" · "))));
            }
            case "rules" -> game.tell(p, "rules", arg("rules", game.getConfig().getString("teams.rules")));
            case "board" -> {
                game.tell(p, "board");
                season.bounties.entrySet().stream().sorted(Map.Entry.<UUID, Integer>comparingByValue().reversed()).limit(20)
                    .forEach(e -> row(p, e.getKey(), e.getValue()));
                if (season.bounties.isEmpty()) game.tell(p, "empty");
            }
            case "hall" -> {
                game.tell(p, "hall");
                var ranks = season.closed ? season.podium : season.ranking();
                ranks.stream().limit(10).forEach(id -> {
                    var m = season.members.get(id);
                    row(p, id, m.stat("eliminations") + " / " + m.stat("kills") + " / " + m.hearts);
                });
                if (ranks.isEmpty()) game.tell(p, "empty");
            }
            case "help" -> game.tell(p, "help", arg("tool", game.getConfig().getString("claims.tool")));
            default -> {
                if (!game.playing(p)) { game.tell(p, "invalid"); return; }
                boolean ok = switch (op) {
                    case "claim" -> game.land.create(p);
                    case "trust", "untrust", "unclaim" -> game.land.edit(p, op, target);
                    case "revive" -> revive(p, target);
                    case "bounty" -> args.length == 3 && bounty(p, target, args[2]);
                    case "collect" -> collect(p);
                    default -> false;
                };
                if (ok) game.save();
                game.tell(p, ok ? "done" : "invalid");
            }
        }
    }
    private void row(Player p, UUID id, Object value) {
        game.tell(p, "row", arg("name", game.season.members.get(id).name), arg("value", value));
    }
    private boolean revive(Player p, UUID target) {
        var hand = p.getInventory().getItemInMainHand();
        if (!game.items.marked(hand, "revive") || !game.season.revive(p.getUniqueId(), target, game.revived, game.now())) return false;
        p.getInventory().setItemInMainHand(hand.subtract());
        var subject = Bukkit.getPlayer(target);
        if (subject != null) {
            subject.setGameMode(GameMode.SURVIVAL);
            game.apply(subject);
            us.jcedeno.nexus.core.NexusApi.get().cosmetics().objective(subject, subject.getLocation(), "revive");
        }
        game.announce("revived", target);
        return true;
    }
    private boolean bounty(Player p, UUID target, String raw) {
        int amount;
        try { amount = Integer.parseInt(raw); } catch (NumberFormatException ex) { return false; }
        int cap = game.getConfig().getInt("bounties.max-on-target");
        int total = game.season.bounties.getOrDefault(target, 0);
        if (amount < 1 || amount > cap - total || target == null || target.equals(p.getUniqueId()) ||
            game.season.members.get(target).hearts == 0) return false;
        var diamond = new ItemStack(Material.DIAMOND);
        if (!p.getInventory().containsAtLeast(diamond, amount)) return false;
        p.getInventory().removeItem(diamond.asQuantity(amount));
        game.season.bounties.put(target, total + amount);
        return true;
    }
    private boolean collect(Player p) {
        var m = game.member(p);
        if (m.purse <= 0) return false;
        int requested = (int) Math.min(64, m.purse);
        var left = p.getInventory().addItem(new ItemStack(Material.DIAMOND, requested));
        int given = requested - left.values().stream().mapToInt(ItemStack::getAmount).sum();
        m.purse -= given;
        return given > 0;
    }
}
