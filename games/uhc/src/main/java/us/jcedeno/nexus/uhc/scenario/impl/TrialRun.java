package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.Random;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.TrialSpawner;
import org.bukkit.block.Vault;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootTables;

/** Plans a seed-positioned, single-chunk trial chamber under the prepared match center. */
public final class TrialRun extends Rule {
    private static final int WIDTH = 9;
    private static final int HEIGHT = 6;
    private static final int ENTRANCE = 2;
    private int column;
    private World building;
    private int x;
    private int y;
    private int z;
    private int surface;

    TrialRun() {
        super("trialrun", "Trial Run", Material.TRIAL_SPAWNER, "A trial chamber under center holds a breeze spawner and a vault.");
    }

    @Override public boolean lobbyOnly() { return true; }

    /** Advances feature construction while world preparation holds the center chunk loaded. */
    public boolean prepare(Location center) {
        var world = center.getWorld();
        if (building != world) {
            building = world;
            column = 0;
            var random = new Random(world.getSeed());
            x = 2 + random.nextInt(3);
            z = 2 + random.nextInt(3);
            surface = world.getHighestBlockYAt(x + ENTRANCE, z + ENTRANCE);
            y = Math.max(world.getMinHeight() + 1,
                Math.min(surface, center.getBlockY()) - integer("depth", 18, 12, 32));
        }
        for (int i = 0; i < 12 && column < WIDTH * WIDTH; i++, column++) {
            buildColumn(column % WIDTH, column / WIDTH);
        }
        if (column < WIDTH * WIDTH) return false;
        entrance();
        trial();
        building = null;
        return true;
    }

    private void buildColumn(int dx, int dz) {
        boolean wall = dx == 0 || dz == 0 || dx == WIDTH - 1 || dz == WIDTH - 1;
        for (int dy = 0; dy <= HEIGHT; dy++) {
            boolean shell = wall || dy == 0 || dy == HEIGHT;
            building.getBlockAt(x + dx, y + dy, z + dz).setType(shell ? Material.TUFF_BRICKS : Material.AIR, false);
        }
    }

    private void entrance() {
        var ladder = Bukkit.createBlockData(Material.LADDER, "[facing=east]");
        for (int level = y + 1; level <= surface; level++) {
            building.getBlockAt(x + ENTRANCE - 1, level, z + ENTRANCE).setType(Material.TUFF_BRICKS, false);
            building.getBlockAt(x + ENTRANCE, level, z + ENTRANCE).setBlockData(ladder, false);
        }
        building.getBlockAt(x + ENTRANCE - 1, surface + 1, z + ENTRANCE).setType(Material.COPPER_BULB, false);
        building.getBlockAt(x + ENTRANCE, surface + 1, z + ENTRANCE).setType(Material.AIR, false);
    }

    private void trial() {
        var spawnerBlock = building.getBlockAt(x + 4, y + 1, z + 4);
        spawnerBlock.setType(Material.TRIAL_SPAWNER, false);
        if (spawnerBlock.getState() instanceof TrialSpawner spawner) {
            var normal = spawner.getNormalConfiguration();
            normal.setSpawnedType(EntityType.BREEZE);
            normal.setBaseSimultaneousEntities(2);
            normal.setBaseSpawnsBeforeCooldown(integer("breezes", 4, 1, 8));
            normal.setPossibleRewards(java.util.Map.of(LootTables.TRIAL_CHAMBER_KEY.getLootTable(), 1));
            var ominous = spawner.getOminousConfiguration();
            ominous.setSpawnedType(EntityType.BREEZE);
            ominous.setPossibleRewards(java.util.Map.of(LootTables.TRIAL_CHAMBER_KEY.getLootTable(), 1));
            spawner.update(false, false);
        }
        var vaultBlock = building.getBlockAt(x + 6, y + 1, z + 6);
        vaultBlock.setType(Material.VAULT, false);
        if (vaultBlock.getState() instanceof Vault vault) {
            vault.setKeyItem(ItemStack.of(Material.TRIAL_KEY));
            vault.setLootTable(LootTables.TRIAL_CHAMBERS_REWARD.getLootTable());
            vault.update(false, false);
        }
    }

    @Override void stop() { building = null; }
}
