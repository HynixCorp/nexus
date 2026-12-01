package us.jcedeno.nexus.uhc.scenario.impl;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import org.bukkit.GameRules;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.inventory.FurnaceStartSmeltEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.game.event.GameStartEvent;
import us.jcedeno.nexus.uhc.config.UhcSettings;

/** Accelerates the normal UHC match and bundles resource-gathering rules. */
public final class UhcRun extends PlayerBonuses {
    public UhcRun() {
        super("uhcrun", "UHC Run", Material.GOLD_BLOCK,
                "Shorter match timers, faster tools, smelting and ore XP. Includes CutClean, HasteyBoys, Timber and LuckyLeaves.");
    }

    @Override public List<String> includes() { return List.of("cutclean", "hasteyboys", "timber", "luckyleaves"); }
    @Override public boolean lobbyOnly() { return true; }

    /** Applies run pacing once at launch, leaving lobby and preset rules editable. */
    public UhcSettings launchRules(UhcSettings base) {
        return accelerated(base, integer("timer-percent", 50, 10, 100), flag("nether", false));
    }

    static UhcSettings accelerated(UhcSettings base, int percent, boolean nether) {
        var changes = new EnumMap<us.jcedeno.nexus.uhc.config.Rule, String>(us.jcedeno.nexus.uhc.config.Rule.class);
        for (var setting : List.of(FINAL_HEAL, PVP, MEETUP, DEATHMATCH, NETHER_CLOSE, DEADLINE, LATE_JOIN)) {
            changes.put(setting, Integer.toString(scaled(base.number(setting), percent)));
        }
        int meetup = scaled(base.number(MEETUP), percent);
        int finalEnd = scaled(base.number(MEETUP) + base.number(BORDER_SPEED), percent);
        int limit = Math.max(meetup + 1, scaled(base.number(DEADLINE), percent));
        if (base.number(DEATHMATCH) >= 0) {
            limit = Math.max(limit, scaled(base.number(DEATHMATCH), percent) + 1);
        }
        changes.put(DEADLINE, Integer.toString(limit));
        changes.put(BORDER_SPEED, Integer.toString(finalEnd - meetup));
        changes.put(NETHER, Boolean.toString(nether && base.enabled(NETHER)));
        var steps = new ArrayList<String>();
        int previous = -1;
        for (var step : base.borderSteps()) {
            int start = scaled(step.atSeconds(), percent);
            if (start >= meetup || start <= previous) continue;
            int end = scaled(step.atSeconds() + step.durationSeconds(), percent);
            steps.add(start + ":" + step.diameter() + ":" + (end - start));
            previous = start;
        }
        changes.put(BORDER_SCHEDULE, String.join(",", steps));
        return base.edit(changes);
    }

    private static int scaled(int seconds, int percent) {
        return seconds < 0 ? seconds : Math.ceilDiv(seconds * percent, 100);
    }

    @EventHandler
    public void startMatch(GameStartEvent event) {
        if (event.session() == context.session()) accelerateGrowth();
    }

    private void accelerateGrowth() {
        context.dimension(World.Environment.NORMAL).ifPresent(world ->
                world.setGameRule(GameRules.RANDOM_TICK_SPEED, integer("random-tick-speed", 12, 3, 60)));
    }

    /** Marks a started run so a resumed match reapplies world rules that a crash may not have saved. */
    @Override public java.util.Map<String, String> snapshot() {
        return context != null && context.started() ? java.util.Map.of("started", "true") : java.util.Map.of();
    }

    @Override public void restore(java.util.Map<String, String> state) { accelerateGrowth(); }

    @Override void refresh(Player player) {
        effect(player, PotionEffectType.NIGHT_VISION, 0, 480);
        effect(player, PotionEffectType.SPEED, integer("speed-level", 1, 1, 3) - 1, 60);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void upgrade(PrepareItemCraftEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player) || !playing(player)) return;
        ItemStack result = event.getInventory().getResult();
        if (result == null) return;
        String type = result.getType().name();
        if (type.startsWith("WOODEN_") && result.getType() != Material.WOODEN_SWORD) {
            Material upgraded = Material.getMaterial(type.replace("WOODEN_", "STONE_"));
            if (upgraded != null) {
                event.getInventory().setResult(result.withType(upgraded));
            }
        } else if (result.getType() == Material.BOOK) {
            var books = result.clone();
            books.setAmount(integer("books-per-craft", 3, 1, 16));
            event.getInventory().setResult(books);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void experience(BlockBreakEvent event) {
        if (playing(event.getPlayer()) && OreTypes.isOre(event.getBlock().getType())
                && !event.getPlayer().getInventory().getItemInMainHand()
                        .containsEnchantment(org.bukkit.enchantments.Enchantment.SILK_TOUCH)) {
            event.setExpToDrop(event.getExpToDrop() + integer("ore-extra-xp", 3, 0, 20));
        }
    }

    @EventHandler
    public void smelt(FurnaceStartSmeltEvent event) {
        if (inMatch(event.getBlock().getWorld())) {
            event.setTotalCookTime(Math.min(event.getTotalCookTime(), integer("smelt-ticks", 40, 1, 200)));
        }
    }
}
