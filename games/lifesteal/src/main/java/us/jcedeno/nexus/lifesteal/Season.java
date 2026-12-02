package us.jcedeno.nexus.lifesteal;

import java.util.*;

/** Authoritative season ledger. All mutations are confined to the Paper thread. */
final class Season {
    interface Stats { void add(UUID player, String key, long amount); }
    transient Stats reporter = (id, key, amount) -> {};
    private void add(UUID id, String key, int amount) {
        members.get(id).add(key, amount);
        if (amount > 0) reporter.add(id, key, amount);
    }
    int version = 2;
    String id;
    long starts, ends;
    boolean closed;
    Map<UUID, Member> members = new LinkedHashMap<>();
    Map<String, Long> pairs = new HashMap<>();
    List<Claim> claims = new ArrayList<>();
    Map<UUID, Integer> bounties = new HashMap<>();
    Map<UUID, InventoryCheckpoint> inventoryEscrow = new HashMap<>();
    List<UUID> podium = new ArrayList<>();
    Set<String> chambers = new HashSet<>();

    record InventoryCheckpoint(String receipt, String contents) {}

    static final class Member {
        String name;
        int hearts;
        long purse;
        long joined;
        boolean needsSpawn;
        Double loggedHealth;
        Map<String, Long> stats = new TreeMap<>();
        long stat(String key) { return stats.getOrDefault(key, 0L); }
        void add(String key, int amount) { stats.merge(key, (long) amount, Long::sum); }
    }

    record Claim(UUID owner, UUID world, int x1, int y1, int z1, int x2, int y2, int z2, Set<UUID> trusted) {
        boolean contains(UUID w, int x, int y, int z) {
            return world.equals(w) && x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2;
        }
        boolean intersects(Claim other) {
            return world.equals(other.world) && x1 <= other.x2 && x2 >= other.x1 && y1 <= other.y2 &&
                y2 >= other.y1 && z1 <= other.z2 && z2 >= other.z1;
        }
        boolean allows(UUID player) { return owner.equals(player) || trusted.contains(player); }
    }

    boolean active(long now) { return !closed && now >= starts && now < ends; }
    boolean finish(long now) {
        if (closed || now < ends) return false;
        podium.addAll(ranking());
        closed = true;
        return true;
    }
    List<UUID> ranking() {
        return members.keySet().stream().sorted(Comparator
            .<UUID>comparingLong(id -> members.get(id).stat("eliminations")).reversed()
            .thenComparing(Comparator.<UUID>comparingLong(id -> members.get(id).stat("kills")).reversed())
            .thenComparing(Comparator.<UUID>comparingInt(id -> members.get(id).hearts).reversed())
            .thenComparing(UUID::compareTo)).toList();
    }

    Member join(UUID player, String name, int initial, long now) {
        var m = members.computeIfAbsent(player, key -> {
            var member = new Member();
            member.hearts = initial;
            member.joined = Math.max(starts, now);
            return member;
        });
        m.name = name;
        if (active(now)) m.add("games_played", 1);
        return m;
    }
    boolean gain(UUID id, int cap) {
        var m = members.get(id);
        if (m.hearts <= 0 || m.hearts >= cap) return false;
        m.hearts++;
        add(id, "hearts_gained", 1);
        return true;
    }
    record Death(boolean eliminated, boolean gained, boolean credited) {}
    Death death(UUID victim, UUID killer, boolean alt, long now, long cooldown, int cap, int naturalLoss) {
        Member v = members.get(victim);
        if (v == null || v.hearts == 0 || !active(now)) return new Death(false, false, false);
        boolean pvp = killer != null && !killer.equals(victim) && members.containsKey(killer);
        int loss = Math.min(v.hearts, pvp ? 1 : naturalLoss);
        v.hearts -= loss;
        add(victim, "deaths", 1);
        add(victim, "hearts_lost", loss);
        if (!pvp) return new Death(v.hearts == 0, false, false);
        String key = killer.compareTo(victim) < 0 ? killer + "/" + victim : victim + "/" + killer;
        pairs.values().removeIf(until -> until <= now);
        Member k = members.get(killer);
        if (alt || pairs.containsKey(key) || k.hearts == 0) return new Death(v.hearts == 0, false, false);
        pairs.put(key, now + cooldown);
        add(killer, "kills", 1);
        if (v.hearts == 0) add(killer, "eliminations", 1);
        Integer reward = bounties.remove(victim);
        if (reward != null) k.purse = Math.addExact(k.purse, reward);
        return new Death(v.hearts == 0, gain(killer, cap), true);
    }
    boolean revive(UUID actor, UUID target, int hearts, long now) {
        Member m = members.get(target);
        if (!active(now) || m == null || m.hearts != 0 || members.get(actor).hearts == 0) return false;
        m.hearts = hearts;
        m.needsSpawn = true;
        add(target, "hearts_gained", hearts);
        add(actor, "revives", 1);
        return true;
    }
    UUID lookup(String name) {
        return members.entrySet().stream().filter(e -> e.getValue().name.equalsIgnoreCase(name))
            .map(Map.Entry::getKey).findFirst().orElse(null);
    }
}
