package us.jcedeno.nexus.prison;

import java.util.Comparator;
import java.util.Locale;
import java.util.function.ToLongFunction;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.proto.v1.GetProgressionLeaderboardRequest;
import us.jcedeno.nexus.proto.v1.ProgressionMetric;
import us.jcedeno.nexus.proto.v1.ProgressionPeriod;

/** Player command adapter. Prices and rank access are checked against the same live ledger used by mining. */
final class PrisonCommands {
    private final PrisonPlugin plugin;

    PrisonCommands(PrisonPlugin plugin) { this.plugin = plugin; }

    void run(Player p, String[] args) {
        var realm = plugin.realm;
        if (realm == null) { plugin.tell(p, "load-failed"); return; }
        var id = p.getUniqueId();
        var m = realm.players.get(id);
        var rules = plugin.rules;
        try {
            switch (args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT)) {
                case "status", "backpack" -> plugin.tell(p, "status", "rank", Rules.letter(m.rank),
                    "prestige", m.prestige, "balance", m.balance, "ore", m.bag, "capacity", Realm.capacity(m, rules),
                    "blocks", m.blocksMined, "sessions", m.sessions);
                case "pick" -> plugin.pick(p, m);
                case "mine" -> {
                    int target = m.rank;
                    if (args.length > 1) {
                        String rank = args[1].toUpperCase(Locale.ROOT);
                        if (!rank.matches("[A-Z]")) throw new Realm.Refused("rank-locked");
                        target = rank.charAt(0) - 'A';
                        if (target > m.rank) throw new Realm.Refused("rank-locked");
                    }
                    plugin.mines.visit(p, target);
                }
                case "trial" -> {
                    if (m.rank < rules.trialRank()) throw new Realm.Refused("rank-locked");
                    plugin.mines.visit(p, Mines.TRIAL);
                }
                case "cell" -> {
                    if (args.length == 2 && args[1].equalsIgnoreCase("buy")) realm.buyDeed(m, rules);
                    if (m.deed == 0) plugin.tell(p, "deed", "price", rules.deedPrice());
                    else plugin.mines.visit(p, Mines.TRIAL + m.deed);
                }
                case "sell", "sellall" -> plugin.tell(p, "sold", "amount", realm.sell(m, rules), "balance", m.balance);
                case "autosell" -> plugin.toggle(p, m);
                case "rankup" -> {
                    realm.rankup(m, rules);
                    plugin.reporter.add(id, "rankups", 1);
                    plugin.tell(p, "ranked", "rank", Rules.letter(m.rank));
                }
                case "prestige" -> {
                    if (args.length != 2 || !args[1].equalsIgnoreCase("confirm")) throw new Realm.Refused("confirm");
                    realm.prestige(id);
                    plugin.reporter.add(id, "prestiges", 1);
                    plugin.refreshTag(p, m);
                    plugin.pick(p, m);
                    plugin.mines.visit(p, 0);
                    NexusApi.get().cosmetics().objective(p, p.getLocation(), "prestige");
                    plugin.tell(p, "prestiged", "level", m.prestige);
                }
                case "upgrade" -> {
                    if (args.length == 1) {
                        for (var kind : Realm.Upgrade.values())
                            plugin.tell(p, "upgrade-price", "kind", kind, "level", m.level(kind),
                                "cost", (m.level(kind) + 1L) * rules.upgradeBase(), "cap", rules.maxUpgrade());
                    } else {
                        var kind = Realm.Upgrade.valueOf(args[1].toUpperCase(Locale.ROOT));
                        realm.upgrade(m, kind, rules);
                        plugin.pick(p, m);
                        plugin.tell(p, "upgraded", "kind", kind, "level", m.level(kind));
                    }
                }
                case "market" -> market(p, args);
                case "top" -> top(p, args);
                default -> {
                    plugin.tell(p, "help");
                    plugin.tell(p, "next-price", "cost", (m.rank + 1L) * rules.rankBase(), "price", rules.price());
                }
            }
        } catch (Realm.Refused e) { plugin.tell(p, e.key); }
        catch (IndexOutOfBoundsException | IllegalArgumentException e) { plugin.tell(p, "usage"); }
    }

    private void market(Player p, String[] args) {
        var realm = plugin.realm;
        var id = p.getUniqueId();
        switch (args.length < 2 ? "browse" : args[1].toLowerCase(Locale.ROOT)) {
            case "list" -> {
                var lot = realm.list(id, Integer.parseInt(args[2]), Long.parseLong(args[3]), plugin.rules);
                plugin.tell(p, "listed", "id", lot.id());
            }
            case "buy", "cancel" -> {
                var lot = realm.take(id, Long.parseLong(args[2]), plugin.rules, args[1].equalsIgnoreCase("cancel"));
                plugin.tell(p, "received", "id", lot.id(), "ore", lot.ore());
            }
            case "browse" -> {
                int page = args.length < 3 ? 1 : Integer.parseInt(args[2]);
                if (page < 1) throw new Realm.Refused("usage");
                plugin.tell(p, "market", "page", page, "pages", Math.max(1, (realm.listings.size() + 7) / 8));
                realm.listings.values().stream().skip(8L * (page - 1)).limit(8).forEach(l ->
                    plugin.tell(p, "offer", "id", l.id(), "ore", l.ore(), "price", l.price(), "name", realm.players.get(l.seller()).name));
            }
            default -> throw new Realm.Refused("usage");
        }
    }

    private void top(Player p, String[] args) {
        String stat = args.length > 1 ? args[1] : "prestiges";
        ToLongFunction<Realm.Miner> score = switch (stat) {
            case "prestiges" -> m -> m.prestige;
            case "blocks_mined" -> m -> m.blocksMined;
            default -> throw new Realm.Refused("usage");
        };
        if (plugin.progression == null) {
            localTop(p, stat, score);
            return;
        }
        var request = GetProgressionLeaderboardRequest.newBuilder().setGameType("prison").setStatKey(stat)
            .setMetric(ProgressionMetric.PROGRESSION_METRIC_STAT).setPeriod(ProgressionPeriod.PROGRESSION_PERIOD_ALL_TIME)
            .setLimit(10).build();
        plugin.progression.getLeaderboard(request).whenComplete((response, error) -> {
            if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (!p.isOnline()) return;
                if (error != null || response.getEntriesCount() == 0) {
                    localTop(p, stat, score);
                    return;
                }
                plugin.tell(p, stat.equals("blocks_mined") ? "hundreds-board" : "prestige-board");
                response.getEntriesList().forEach(e -> plugin.tell(p, "score", "name", e.getPlayer().getName(), "value", e.getValue()));
            });
        });
    }

    private void localTop(Player p, String stat, ToLongFunction<Realm.Miner> score) {
        plugin.tell(p, "local-board", "stat", stat);
        plugin.realm.players.values().stream().sorted(Comparator.comparingLong(score).reversed()
            .thenComparing(m -> m.name)).limit(10)
            .forEach(m -> plugin.tell(p, "score", "name", m.name, "value", score.applyAsLong(m)));
    }
}
