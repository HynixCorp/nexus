package us.jcedeno.nexus.skyblock;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;

final class Island {
    enum Role {
        OWNER, MEMBER, COOP, VISITOR;

        boolean builds() {
            return this != VISITOR;
        }

        boolean progresses() {
            return this == OWNER || this == MEMBER;
        }
    }

    enum Weather { WORLD, CLEAR, RAIN }
    enum Time { WORLD, DAY, NIGHT }

    UUID id;
    int slot;
    UUID owner;
    String season;
    long nextReset;
    boolean visitors;
    boolean pvp;
    boolean mobs = true;
    Time time = Time.WORLD;
    Weather weather = Weather.WORLD;
    int size;
    int members;
    int generator;
    long placed;
    long completed;
    long reportedLevel;
    long trialWindow = -1;
    int trialKills;
    long trialPaid = -1;
    Map<UUID, Role> roster = new HashMap<>();
    Map<String, PlotGrid.Point> warps = new HashMap<>();
    PlotGrid.Point home;
    Map<String, Map<String, Integer>> chunks = new HashMap<>();
    Set<String> devices = new HashSet<>();
    Set<String> claims = new HashSet<>();

    Island() {}

    Island(UUID owner, int slot, String season, long nextReset) {
        id = UUID.randomUUID();
        this.owner = owner;
        this.slot = slot;
        this.season = season;
        this.nextReset = nextReset;
    }

    Island copy() {
        var copy = new Island();
        copy.id = id;
        copy.slot = slot;
        copy.owner = owner;
        copy.season = season;
        copy.nextReset = nextReset;
        copy.visitors = visitors;
        copy.pvp = pvp;
        copy.mobs = mobs;
        copy.time = time;
        copy.weather = weather;
        copy.size = size;
        copy.members = members;
        copy.generator = generator;
        copy.placed = placed;
        copy.completed = completed;
        copy.reportedLevel = reportedLevel;
        copy.trialWindow = trialWindow;
        copy.trialKills = trialKills;
        copy.trialPaid = trialPaid;
        copy.roster = Map.copyOf(roster);
        copy.warps = Map.copyOf(warps);
        copy.home = home;
        copy.chunks = Map.copyOf(chunks);
        copy.devices = Set.copyOf(devices);
        copy.claims = Set.copyOf(claims);
        return copy;
    }

    Role role(UUID player) {
        return owner.equals(player) ? Role.OWNER : roster.getOrDefault(player, Role.VISITOR);
    }

    boolean admits(UUID player) {
        return role(player).builds() || visitors;
    }

    int radius(RealmConfig config) {
        return config.tier(RealmConfig.Upgrade.SIZE, size).value();
    }

    int tier(RealmConfig.Upgrade upgrade) {
        return switch (upgrade) {
            case SIZE -> size;
            case MEMBERS -> members;
            case GENERATOR -> generator;
        };
    }

    void upgrade(RealmConfig.Upgrade upgrade) {
        switch (upgrade) {
            case SIZE -> size++;
            case MEMBERS -> members++;
            case GENERATOR -> generator++;
        }
    }

    long level(RealmConfig config) {
        long points = 0;
        for (var counts : chunks.values()) {
            for (var value : config.values().entrySet()) {
                points += (long) counts.getOrDefault(value.getKey().name(), 0) * value.getValue();
            }
        }
        return points / config.points();
    }

    long count(Material type) {
        return chunks.values().stream().mapToLong(chunk -> chunk.getOrDefault(type.name(), 0)).sum();
    }

    void reset(int newSlot, String newSeason, long cooldown) {
        slot = newSlot;
        season = newSeason;
        nextReset = cooldown;
        placed = 0;
        warps.clear();
        home = null;
        chunks.clear();
        devices.clear();
        trialWindow = -1;
        trialKills = 0;
    }
}
