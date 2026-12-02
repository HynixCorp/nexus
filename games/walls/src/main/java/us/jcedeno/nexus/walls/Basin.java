package us.jcedeno.nexus.walls;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.TrialSpawner;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootTables;

final class Basin {
    final World world;
    final Rules rules;
    private int nextColumn;

    Basin(World world, Rules rules) {
        this.world = world;
        this.rules = rules;
        var border = world.getWorldBorder();
        border.setCenter(.5, .5);
        border.setSize(rules.radius() * 2 + 1);
        border.setDamageBuffer(0);
    }

    private Block at(int team, int x, int y, int z) {
        return world.getBlockAt((team & 1) == 0 ? x : -x, y, (team & 2) == 0 ? z : -z);
    }

    Block core(int team) {
        int h = rules.radius() * 2 / 3;
        return at(team, h, BasinGenerator.SURFACE + 1, h);
    }

    Location spawn(int team) { return core(team).getLocation().clone().add(.5, 0, (team & 2) == 0 ? 2.5 : -1.5); }
    Block barrel(int team) { return core(team).getRelative(3, 0, 0); }

    void stock(int team) {
        if (rules.classes()) {
            core(team).setType(rules.core(), false);
            barrel(team).setType(Material.BARREL, false);
            barrel(team).getRelative(0, 0, 1).setType(Material.CRAFTER, false);
        }
    }

    void stockTrial(int team) {
        int trial = rules.radius() / 2;
        var block = at(team, trial, BasinGenerator.SURFACE - 8, trial);
        block.setType(Material.TRIAL_SPAWNER, false);
        if (block.getState() instanceof TrialSpawner spawner) {
            for (var config : java.util.List.of(spawner.getNormalConfiguration(), spawner.getOminousConfiguration())) {
                config.setSpawnedType(EntityType.BREEZE);
                config.setPossibleRewards(java.util.Map.of(LootTables.TRIAL_CHAMBERS_REWARD_COMMON.getLootTable(), 1));
            }
            spawner.update(true, false);
        }
        var food = at(team, trial + 2, BasinGenerator.SURFACE - 8, trial);
        food.setType(Material.BARREL, false);
        if (food.getState() instanceof Barrel chest) {
            chest.setLootTable(LootTables.TRIAL_CHAMBERS_SUPPLY.getLootTable());
            chest.update(true, false);
        }
    }

    boolean supply(int team, Material product) {
        Block barrel = barrel(team);
        if (barrel.getRelative(0, 0, 1).getType() != Material.CRAFTER || !(barrel.getState() instanceof Barrel store)) return false;
        return store.getInventory().addItem(ItemStack.of(product)).isEmpty();
    }

    boolean quadrant(int team, Location loc) {
        int x = loc.getBlockX(), z = loc.getBlockZ();
        return loc.getWorld() == world && x != 0 && z != 0 && Math.max(Math.abs(x), Math.abs(z)) <= rules.radius()
            && team == ((x < 0 ? 1 : 0) + (z < 0 ? 2 : 0));
    }

    boolean drop() {
        int width = rules.radius() * 2 + 1;
        int stop = Math.min(2 * width, nextColumn + rules.dropBudget());
        for (; nextColumn < stop; nextColumn++) {
            int offset = nextColumn % width - rules.radius();
            for (int y = BasinGenerator.SURFACE + 1; y <= BasinGenerator.SURFACE + rules.height(); y++) {
                var b = world.getBlockAt(nextColumn < width ? offset : 0, y, nextColumn < width ? 0 : offset);
                if (b.getType() == Material.REINFORCED_DEEPSLATE) b.setType(Material.AIR, false);
            }
        }
        return nextColumn == 2 * width;
    }

    void shrink(long combatTicks) {
        double start = rules.radius() * 2 + 1;
        double fraction = Math.min(1, combatTicks / (20.0 * rules.shrink()));
        world.getWorldBorder().setSize(start + (rules.finalWidth() - start) * fraction);
    }
}
