package us.jcedeno.nexus.prison;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;

/** Validated gameplay settings. Rank zero corresponds to A. */
record Rules(int rankBase, int price, int upgradeBase, int maxUpgrade, int multiplier, int capacity,
             int deedPrice, int maxListings, int width, int depth, int top, int batch, int micros,
             int interval, int depletion, int seasonDays, int seasonal, List<List<Material>> ranks,
             List<List<Material>> seasons, int trialRank, List<Material> trialPalette, int breezeTicks,
             String vaultLoot, int windPercent, int windCooldown, int globalCooldown, int saveTicks, int sessionMinutes) {
    static Rules load(FileConfiguration c, Map<String,String> settings) {
        var reader = new Reader(c, settings);
        var ranks = reader.palettes("mine.ranks");
        var seasons = reader.palettes("mine.seasons");
        if (ranks.size() != 26 || seasons.isEmpty()) throw new IllegalArgumentException("Expected A-Z ranks and seasons");
        return new Rules(reader.num("economy.rank-base",1,1000000), reader.num("economy.ore-price",1,1000000),
            reader.num("economy.upgrade-base",1,1000000), reader.num("economy.max-upgrade",1,5),
            reader.num("economy.multiplier-percent",1,100), reader.num("economy.backpack-capacity",1,100000),
            reader.num("economy.private-mine-price",1,100000000), reader.num("economy.max-listings",1,100),
            reader.num("mine.width",3,12), reader.num("mine.depth",1,16), reader.num("mine.top-y",32,310),
            reader.num("mine.blocks-per-tick",1,2048), reader.num("mine.micros-per-tick",50,5000),
            reader.num("mine.reset-seconds",5,86400)*20, reader.num("mine.depletion-percent",1,100),
            reader.num("mine.season-days",1,365), reader.num("mine.seasonal-percent",0,100), ranks, seasons,
            reader.num("trial.rank",1,26)-1, reader.palette(c.getStringList("trial.palette")),
            reader.num("trial.breeze-respawn-seconds",1,3600)*20, c.getString("trial.vault-loot"),
            reader.num("wind.percent-per-level",0,20), reader.num("wind.cooldown-ticks",1,12000),
            reader.num("wind.global-cooldown-ticks",1,1200), reader.num("save-ticks",1,1200),
            reader.num("session-minutes",1,60));
    }

    long proceeds(long ore, int multiplierLevel) {
        return ore * price * (100L + multiplier * multiplierLevel) / 100;
    }

    boolean windProc(int level, int roll) {
        return roll < level * windPercent;
    }

    static String letter(int rank) {
        return Character.toString('A' + rank);
    }

    private record Reader(FileConfiguration config, Map<String,String> overrides) {
        int num(String key, int min, int max) {
            int value = Integer.parseInt(overrides.getOrDefault("prison." + key, String.valueOf(config.getInt(key))));
            if (value < min || value > max) throw new IllegalArgumentException("Invalid " + key + ": " + value);
            return value;
        }

        List<List<Material>> palettes(String key) {
            var result = new ArrayList<List<Material>>();
            for (var row : config.getList(key, List.of())) result.add(palette((List<?>) row));
            return List.copyOf(result);
        }

        List<Material> palette(List<?> row) {
            var result = row.stream().map(v -> Material.valueOf(v.toString())).toList();
            if (result.isEmpty() || result.stream().anyMatch(m -> !m.isBlock() || !m.isSolid() || m.hasGravity()))
                throw new IllegalArgumentException("Invalid mine palette: " + row);
            return result;
        }
    }
}
