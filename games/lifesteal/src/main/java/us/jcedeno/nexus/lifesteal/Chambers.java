package us.jcedeno.nexus.lifesteal;

import org.bukkit.*;
import org.bukkit.block.TrialSpawner;
import org.bukkit.entity.EntityType;

/** Generates one small underground copper trial chamber per configured chunk at season creation. */
final class Chambers {
    private final LifestealPlugin game;
    Chambers(LifestealPlugin game) { this.game = game; }
    void seed() {
        var world = game.world();
        var spawn = world.getSpawnLocation();
        for (String offset : game.getConfig().getStringList("chambers.offsets")) {
            if (game.season.closed || game.season.chambers.contains(offset)) continue;
            var coords = offset.split(",");
            int cx = (spawn.getBlockX() >> 4) + Integer.parseInt(coords[0].trim());
            int cz = (spawn.getBlockZ() >> 4) + Integer.parseInt(coords[1].trim());
            int y = Math.clamp(game.getConfig().getInt("chambers.y"), world.getMinHeight()+1, world.getMaxHeight()-7);
            var mob = EntityType.valueOf(game.getConfig().getString("chambers.mob"));
            world.getChunkAtAsync(cx, cz).thenAccept(chunk -> {
                if (!game.isEnabled() || !game.ready() || game.season.chambers.contains(offset)) return;
                for (int x = 2; x <= 12; x++) for (int z = 2; z <= 12; z++) for (int dy = 0; dy <= 5; dy++) {
                    boolean wall = x == 2 || z == 2 || x == 12 || z == 12 || dy == 0 || dy == 5;
                    Material type = !wall ? Material.AIR : dy == 5 ? Material.OCHRE_FROGLIGHT :
                        dy == 0 ? Material.CUT_COPPER : Material.TUFF_BRICKS;
                    chunk.getBlock(x, y+dy, z).setType(type, false);
                }
                var center = chunk.getBlock(7, y+1, 7);
                center.setType(Material.TRIAL_SPAWNER);
                var trial = (TrialSpawner) center.getState();
                trial.getNormalConfiguration().setSpawnedType(mob);
                trial.getOminousConfiguration().setSpawnedType(mob);
                trial.update();
                vault(chunk.getBlock(4, y+1, 4), false);
                vault(chunk.getBlock(10, y+1, 10), true);
                game.season.chambers.add(offset);
                game.save();
            }).exceptionally(error -> {
                game.getLogger().log(java.util.logging.Level.SEVERE, "Cannot seed trial chamber " + offset, error);
                return null;
            });
        }
    }
    private void vault(org.bukkit.block.Block block, boolean ominous) {
        block.setType(Material.VAULT, false);
        var data = (org.bukkit.block.data.type.Vault) block.getBlockData();
        data.setOminous(ominous);
        block.setBlockData(data, false);
        var vault = (org.bukkit.block.Vault) block.getState();
        vault.setKeyItem(new org.bukkit.inventory.ItemStack(ominous ? Material.OMINOUS_TRIAL_KEY : Material.TRIAL_KEY));
        String table = "chests/trial_chambers/reward" + (ominous ? "_ominous" : "");
        vault.setLootTable(java.util.Objects.requireNonNull(Bukkit.getLootTable(NamespacedKey.minecraft(table))));
        vault.update();
    }
}
