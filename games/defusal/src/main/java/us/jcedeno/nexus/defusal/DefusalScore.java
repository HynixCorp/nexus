package us.jcedeno.nexus.defusal;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class DefusalScore {
    private final DefusalRules rules;
    private final Map<UUID, Account> accounts = new java.util.HashMap<>();
    private final Map<DefusalTeam, Integer> wins = new EnumMap<>(DefusalTeam.class);
    private final Map<DefusalTeam, Integer> losses = new EnumMap<>(DefusalTeam.class);
    private int rounds;
    private DefusalTeam attackers = DefusalTeam.EMBER;

    private static final class Account {
        final DefusalTeam team;
        int money;

        Account(DefusalTeam team, int money) {
            this.team = team;
            this.money = money;
        }
    }

    DefusalScore(DefusalRules rules, Map<UUID, DefusalTeam> roster) {
        this.rules = rules;
        roster.forEach((id, team) -> accounts.put(id, new Account(team, rules.economy().starting())));
        for (var team : DefusalTeam.values()) {
            wins.put(team, 0);
            losses.put(team, 0);
        }
    }

    Set<UUID> players() { return accounts.keySet(); }
    DefusalTeam team(UUID id) { return accounts.get(id).team; }
    DefusalTeam attackers() { return attackers; }
    int roundNumber() { return rounds + 1; }
    int wins(DefusalTeam team) { return wins.get(team); }
    int balance(UUID player) { return accounts.get(player).money; }

    boolean spend(UUID player, int cost) {
        var account = accounts.get(player);
        if (cost < 0 || account.money < cost) return false;
        account.money -= cost;
        return true;
    }

    void credit(UUID player, int amount) {
        var account = accounts.get(player);
        account.money = Math.min(rules.economy().maximum(), account.money + amount);
    }

    boolean finishRound(DefusalTeam winner) {
        wins.merge(winner, 1, Integer::sum);
        rounds++;
        losses.put(winner, 0);
        int consecutive = losses.merge(winner.other(), 1, Integer::sum);
        var economy = rules.economy();
        int lossIncome = Math.min(economy.lossCap(), economy.loss() + (consecutive - 1) * economy.lossStep());
        accounts.forEach((id, account) -> credit(id, account.team == winner ? economy.win() : lossIncome));
        return wins(winner) >= rules.winsNeeded();
    }

    boolean swapIfHalftime() {
        if (rounds != rules.halftime() || attackers != DefusalTeam.EMBER) return false;
        attackers = attackers.other();
        losses.replaceAll((team, old) -> 0);
        accounts.values().forEach(account -> account.money = rules.economy().starting());
        return true;
    }
}
