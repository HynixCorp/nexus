package us.jcedeno.nexus.skyblock;

import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

final class IslandCommands {
    private static final List<String> ACTIONS = List.of("create", "home", "lobby", "info", "level", "top", "visit",
        "invite", "accept", "kick", "leave", "transfer", "settings", "sethome", "warps", "setwarp", "delwarp",
        "warp", "reset", "challenges", "rewards", "upgrade", "trial", "balance", "shop", "auction", "claim");
    private final SkyBlockRealm realm;
    private final MarketCommands market;

    IslandCommands(SkyBlockRealm realm) {
        this.realm = realm;
        market = new MarketCommands(realm);
    }

    CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder) {
        ACTIONS.stream().filter(action -> action.startsWith(builder.getRemainingLowerCase())).forEach(builder::suggest);
        return builder.buildFuture();
    }

    int run(Player player, String input) {
        if (!realm.ready()) {
            realm.send(player, "unavailable");
            return 0;
        }
        if (realm.items.locked(player)) {
            realm.send(player, "saving");
            return 0;
        }
        String[] args = input.strip().split("\\s+");
        args[0] = args[0].toLowerCase(Locale.ROOT);
        UUID id = player.getUniqueId();
        Island island = realm.island(id);
        try {
            switch (args[0]) {
                case "create" -> create(player, island);
                case "lobby" -> realm.lobby(player);
                case "top" -> top(player);
                case "visit" -> visit(player, realm.named(arg(args, 1, 2)));
                case "accept" -> accept(player);
                case "warp" -> warp(player, island, args);
                case "balance", "shop", "auction", "claim" -> market.run(player, args);
                case "" -> realm.send(player, "help");
                default -> local(player, island, args);
            }
            return 1;
        } catch (IllegalArgumentException ignored) {
            realm.send(player, "usage", SkyBlockRealm.value("action", args[0]));
        } catch (CommandDenied denied) {
            realm.send(player, denied.key);
        }
        return 0;
    }

    private void local(Player player, Island island, String[] args) {
        if (island == null) throw new CommandDenied("no-island");
        switch (args[0]) {
            case "home" -> realm.home(player, island);
            case "info" -> realm.send(player, "info", SkyBlockRealm.value("slot", island.slot),
                SkyBlockRealm.value("season", island.season), SkyBlockRealm.value("members", island.roster.size() + 1),
                SkyBlockRealm.value("role", island.role(player.getUniqueId())));
            case "level" -> realm.send(player, "level", SkyBlockRealm.value("level", island.level(realm.config)));
            case "invite" -> invite(player, island, args);
            case "kick" -> kick(player, island, target(arg(args, 1, 2)));
            case "leave" -> leave(player, island);
            case "transfer" -> transfer(player, island, target(arg(args, 1, 2)));
            case "settings" -> settings(player, island, args);
            case "sethome" -> setHome(player, island);
            case "warps" -> realm.send(player, "warps", SkyBlockRealm.value("warps", String.join(", ", island.warps.keySet().stream().sorted().toList())));
            case "setwarp" -> setWarp(player, island, label(arg(args, 1, 2)));
            case "delwarp" -> deleteWarp(player, island, label(arg(args, 1, 2)));
            case "reset" -> reset(player, island, args);
            case "challenges" -> goals(player, island, args, realm.config.challenges(), "challenge");
            case "rewards" -> goals(player, island, args, realm.config.rewards(), "reward");
            case "upgrade" -> upgrade(player, island, args);
            case "trial" -> realm.trials.visit(player, island);
            default -> throw new IllegalArgumentException();
        }
    }

    private void create(Player player, Island island) {
        if (island != null) throw new CommandDenied("already-member");
        if (realm.state.nextSlot >= realm.config.grid().capacity()) throw new CommandDenied("realm-full");
        if (realm.lagging()) throw new CommandDenied("lag");
        UUID id = player.getUniqueId();
        Island created = realm.create(id);
        realm.state.invites.remove(id);
        if (realm.state.starterClaims.add(id)) realm.deliver(id, realm.config.supplies());
        realm.changed(() -> {
            realm.send(player, "created");
            if (created.role(id) == Island.Role.OWNER) realm.home(player, created);
        });
    }

    private void visit(Player player, Island island) {
        if (island == null || !island.admits(player.getUniqueId())) throw new CommandDenied("private");
        realm.home(player, island);
    }

    private void top(Player player) {
        realm.state.islands.values().stream()
            .sorted(java.util.Comparator.<Island>comparingLong(island -> island.level(realm.config)).reversed()
                .thenComparingInt(island -> island.slot))
            .limit(10).forEach(island -> realm.send(player, "top-entry", SkyBlockRealm.value("slot", island.slot),
                SkyBlockRealm.value("level", island.level(realm.config)), SkyBlockRealm.value("owner", island.owner)));
    }

    private void invite(Player player, Island island, String[] args) {
        owner(player, island);
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException();
        var targetPlayer = Bukkit.getPlayerExact(args[1]);
        if (targetPlayer == null) throw new CommandDenied("player-missing");
        var role = args.length == 3 ? Island.Role.valueOf(args[2].toUpperCase(Locale.ROOT)) : Island.Role.MEMBER;
        if (role != Island.Role.MEMBER && role != Island.Role.COOP) throw new IllegalArgumentException();
        UUID target = targetPlayer.getUniqueId();
        if (realm.island(target) != null) throw new CommandDenied("already-member");
        slots(island);
        var invitation = new RealmState.Invite(island.id, player.getUniqueId(), role,
            SkyBlockRealm.now() + realm.config.invite().toMillis());
        realm.state.invites.put(target, invitation);
        realm.changed(() -> {
            if (realm.state.invites.get(target) != invitation) return;
            realm.send(player, "invited", SkyBlockRealm.name(targetPlayer));
            realm.send(targetPlayer, "invite-received", SkyBlockRealm.name(player), SkyBlockRealm.value("role", role));
        });
    }

    private void accept(Player player) {
        UUID id = player.getUniqueId();
        if (realm.island(id) != null) throw new CommandDenied("already-member");
        var invite = realm.state.invites.remove(id);
        if (invite == null) throw new CommandDenied("invite-missing");
        realm.changed();
        Island island = realm.state.islands.get(invite.island());
        if (invite.expires() <= SkyBlockRealm.now() || island == null || !island.owner.equals(invite.inviter())) {
            throw new CommandDenied("invite-missing");
        }
        slots(island);
        island.roster.put(id, invite.role());
        realm.associate(island, id);
        realm.changed(() -> {
            realm.send(player, "invite-accepted");
            if (realm.island(id) == island) realm.home(player, island);
        });
    }

    private void slots(Island island) {
        if (island.roster.size() + 1 >= realm.config.tier(RealmConfig.Upgrade.MEMBERS, island.members).value()) {
            throw new CommandDenied("member-limit");
        }
    }

    private void kick(Player player, Island island, UUID target) {
        owner(player, island);
        if (island.roster.remove(target) == null) throw new CommandDenied("player-missing");
        realm.dissociate(target);
        var kicked = Bukkit.getPlayer(target);
        realm.changed(() -> {
            realm.send(player, "member-kicked");
            if (kicked != null) realm.send(kicked, "you-were-kicked");
        });
    }

    private void leave(Player player, Island island) {
        UUID id = player.getUniqueId();
        if (island.owner.equals(id)) throw new CommandDenied("owner-leave");
        island.roster.remove(id);
        realm.dissociate(id);
        realm.changed(() -> realm.send(player, "left"));
    }

    private void transfer(Player player, Island island, UUID target) {
        owner(player, island);
        if (island.roster.get(target) != Island.Role.MEMBER) throw new CommandDenied("transfer-member");
        island.roster.remove(target);
        island.roster.put(island.owner, Island.Role.MEMBER);
        island.owner = target;
        realm.changed(() -> realm.send(player, "transferred"));
    }

    private void settings(Player player, Island island, String[] args) {
        owner(player, island);
        if (args.length == 1) {
            realm.send(player, "settings", SkyBlockRealm.value("visitors", island.visitors),
                SkyBlockRealm.value("pvp", island.pvp), SkyBlockRealm.value("mobs", island.mobs),
                SkyBlockRealm.value("weather", island.weather), SkyBlockRealm.value("time", island.time));
            return;
        }
        String value = arg(args, 2, 3).toUpperCase(Locale.ROOT);
        switch (args[1]) {
            case "visitors" -> island.visitors = toggle(value);
            case "pvp" -> island.pvp = toggle(value);
            case "mobs" -> island.mobs = toggle(value);
            case "weather" -> island.weather = Island.Weather.valueOf(value);
            case "time" -> island.time = Island.Time.valueOf(value);
            default -> throw new IllegalArgumentException();
        }
        realm.settingsChanged(island);
        realm.changed(() -> realm.send(player, "setting-saved"));
    }

    private void setHome(Player player, Island island) {
        owner(player, island);
        island.home = safePoint(player, island);
        realm.changed(() -> realm.send(player, "home-saved"));
    }

    private void setWarp(Player player, Island island, String label) {
        owner(player, island);
        if (!island.warps.containsKey(label) && island.warps.size() >= realm.config.warps()) {
            throw new CommandDenied("warp-limit");
        }
        island.warps.put(label, safePoint(player, island));
        realm.changed(() -> realm.send(player, "warp-saved"));
    }

    private PlotGrid.Point safePoint(Player player, Island island) {
        var at = player.getLocation();
        if (realm.buildIsland(player, at) != island || !realm.terrain.safe(at)) throw new CommandDenied("unsafe-warp");
        return new PlotGrid.Point(at.getBlockX(), at.getBlockY(), at.getBlockZ());
    }

    private void deleteWarp(Player player, Island island, String label) {
        owner(player, island);
        if (island.warps.remove(label) == null) throw new CommandDenied("warp-missing");
        realm.changed(() -> realm.send(player, "warp-deleted"));
    }

    private void warp(Player player, Island island, String[] args) {
        if (args.length != 2 && args.length != 3) throw new IllegalArgumentException();
        if (args.length == 3) island = realm.named(args[2]);
        if (island == null || !island.admits(player.getUniqueId())) throw new CommandDenied("private");
        var point = island.warps.get(label(args[1]));
        if (point == null) throw new CommandDenied("warp-missing");
        realm.travel(player, island, point, false);
    }

    private void reset(Player player, Island island, String[] args) {
        owner(player, island);
        if (args.length != 2 || !args[1].equals("confirm")) throw new CommandDenied("reset-confirm");
        long left = island.nextReset - SkyBlockRealm.now();
        if (left > 0) {
            realm.send(player, "reset-cooldown", SkyBlockRealm.value("minutes", (left + 59_999) / 60_000));
            return;
        }
        if (realm.state.nextSlot >= realm.config.grid().capacity()) throw new CommandDenied("realm-full");
        if (realm.lagging()) throw new CommandDenied("lag");
        realm.reset(island);
        realm.changed(() -> {
            realm.send(player, "reset");
            realm.home(player, island);
        });
    }

    private void goals(Player player, Island island, String[] args, Map<String, RealmConfig.Goal> goals, String type) {
        UUID id = player.getUniqueId();
        if (args.length == 1) {
            goals.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                var goal = entry.getValue();
                String key = type + ":" + entry.getKey();
                realm.send(player, "goal-entry", SkyBlockRealm.value("id", entry.getKey()),
                    SkyBlockRealm.value("level", goal.level()), SkyBlockRealm.value("coins", goal.coins()),
                    SkyBlockRealm.value("placed", goal.placed()), SkyBlockRealm.value("count", goal.count()),
                    SkyBlockRealm.value("block", goal.block() == null ? "—" : goal.block().name()),
                    SkyBlockRealm.value("status", island.claims.contains(key) ? "claimed" : goal.met(island, realm.config) ? "ready" : "locked"));
            });
            return;
        }
        var name = arg(args, 1, 2);
        var goal = goals.get(name);
        if (goal == null) throw new IllegalArgumentException();
        if (!island.role(id).progresses()) throw new CommandDenied("member-only");
        if (!realm.valued(island)) throw new CommandDenied("valuation-pending");
        if (!goal.met(island, realm.config) || !island.claims.add(type + ":" + name)) throw new CommandDenied("goal-unavailable");
        if (type.equals("challenge")) island.completed++;
        realm.state.credit(id, goal.coins());
        realm.deliver(id, goal.items());
        realm.audit(type + "_claim", id, 0, goal.coins());
        realm.changed(() -> {
            if (type.equals("challenge")) realm.stat(id, "challenges_completed", 1);
            realm.send(player, "goal-claimed", SkyBlockRealm.value("id", name));
            if (player.isOnline()) realm.api.cosmetics().objective(player, player.getLocation(), "skyblock_" + type);
        });
    }

    private void upgrade(Player player, Island island, String[] args) {
        owner(player, island);
        if (args.length == 1) {
            for (var upgrade : RealmConfig.Upgrade.values()) {
                var next = next(island, upgrade);
                realm.send(player, next == null ? "upgrade-max" : "upgrade-entry",
                    SkyBlockRealm.value("upgrade", upgrade.name().toLowerCase(Locale.ROOT)),
                    SkyBlockRealm.value("tier", island.tier(upgrade) + 1),
                    SkyBlockRealm.value("level", next == null ? 0 : next.level()),
                    SkyBlockRealm.value("coins", next == null ? 0 : next.price()));
            }
            return;
        }
        var upgrade = RealmConfig.Upgrade.valueOf(arg(args, 1, 2).toUpperCase(Locale.ROOT));
        if (!realm.valued(island)) throw new CommandDenied("valuation-pending");
        var next = next(island, upgrade);
        if (next == null || island.level(realm.config) < next.level()) throw new CommandDenied("upgrade-unavailable");
        if (!realm.state.debit(player.getUniqueId(), next.price())) throw new CommandDenied("funds");
        island.upgrade(upgrade);
        if (upgrade == RealmConfig.Upgrade.SIZE) {
            for (var chunk : realm.terrain.world.getLoadedChunks()) realm.loaded(chunk);
        }
        realm.audit("upgrade_" + upgrade.name().toLowerCase(Locale.ROOT), player.getUniqueId(), 0, next.price());
        realm.changed(() -> realm.send(player, "upgrade-bought", SkyBlockRealm.value("tier", island.tier(upgrade) + 1)));
    }

    private RealmConfig.Tier next(Island island, RealmConfig.Upgrade upgrade) {
        var tiers = realm.config.upgrades().get(upgrade);
        int index = island.tier(upgrade) + 1;
        return index >= tiers.size() ? null : tiers.get(index);
    }

    private static void owner(Player player, Island island) {
        if (!island.owner.equals(player.getUniqueId())) throw new CommandDenied("owner-only");
    }

    private static UUID target(String name) {
        try {
            return UUID.fromString(name);
        } catch (IllegalArgumentException ignored) {
            var target = Bukkit.getOfflinePlayerIfCached(name);
            if (target == null) throw new CommandDenied("player-missing");
            return target.getUniqueId();
        }
    }

    private static boolean toggle(String value) {
        return switch (value) {
            case "ON" -> true;
            case "OFF" -> false;
            default -> throw new IllegalArgumentException();
        };
    }

    private static String arg(String[] args, int index, int length) {
        MarketCommands.require(args, length);
        return args[index];
    }

    private static String label(String label) {
        if (!label.matches("[a-z0-9_-]{1,20}")) throw new IllegalArgumentException();
        return label;
    }

    private static final class CommandDenied extends RuntimeException {
        final String key;

        CommandDenied(String key) {
            this.key = key;
        }
    }
}
