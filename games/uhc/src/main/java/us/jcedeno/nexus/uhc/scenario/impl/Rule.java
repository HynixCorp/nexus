package us.jcedeno.nexus.uhc.scenario.impl;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import us.jcedeno.nexus.uhc.combat.MatchRules;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import us.jcedeno.nexus.uhc.scenario.Scenario;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;

/** Shared metadata, settings and match-scoped lifecycle for built-in rules. */
abstract class Rule implements Scenario, Listener {
    private final String id;
    private final String name;
    private final Material icon;
    private final String summary;
    private final List<String> conflicts;
    private final List<BukkitTask> tasks = new ArrayList<>();
    ScenarioContext context;
    private YamlConfiguration settings = new YamlConfiguration();

    Rule(String id, String name, Material icon, String summary, String... conflicts) {
        this.id = id;
        this.name = name;
        this.icon = icon;
        this.summary = summary;
        this.conflicts = List.of(conflicts);
    }

    @Override public final String id() { return id; }
    @Override public final String displayName() { return name; }
    @Override public final Material icon() { return icon; }
    @Override public final List<String> description() {
        return List.of(settings.getString("description", "<gray>" + summary));
    }
    @Override public final List<String> incompatibleWith() { return conflicts; }
    @Override public final List<Listener> listeners() { return List.of(this); }

    @Override public final void enable(ScenarioContext context) {
        this.context = context;
        settings = new YamlConfiguration();
        try (var stream = context.plugin().getResource("scenarios/" + id + ".yml")) {
            if (stream != null) {
                settings = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load scenario " + id, ex);
        }
        var overrides = context.plugin().getConfig().getConfigurationSection("scenario-options." + id);
        if (overrides != null) overrides.getValues(true).forEach(settings::set);
        start();
    }

    @Override public final void disable() {
        tasks.forEach(BukkitTask::cancel);
        tasks.clear();
        if (context != null) stop();
        context = null;
    }

    void start() {}
    void stop() {}
    boolean playing(Player player) {
        return player != null && context != null && player.getGameMode() != GameMode.SPECTATOR && context.playing(player);
    }

    boolean inMatch(World world) {
        return context != null && context.started() && context.matchWorld(world);
    }

    boolean deathInMatch(UhcDeathLootEvent event) {
        return event.match() == context && inMatch(event.location().getWorld());
    }

    UUID damageTarget(Entity entity) {
        if (!inMatch(entity.getWorld())) return null;
        if (entity instanceof Player player) return playing(player) ? player.getUniqueId() : null;
        return context.combatBodyOwner(entity.getUniqueId());

    }

    void online(Consumer<Player> action) {
        if (context.started()) context.session().alive().stream()
                .filter(member -> member.state() == Participant.State.ALIVE)
                .forEach(member -> member.player().filter(this::playing)
                        .filter(player -> !player.isDead()).ifPresent(action));
    }

    Optional<Player> creditedKiller(ParticipantEliminatedEvent event) {
        if (context.session() != event.session()) return Optional.empty();
        return event.killer().filter(killer -> !killer.uuid().equals(event.participant().uuid()))
                .flatMap(Participant::player).filter(this::playing);
    }

    void later(long ticks, Runnable action) {
        var delayed = new BukkitRunnable() {
            @Override public void run() {
                tasks.removeIf(task -> task.getTaskId() == getTaskId());
                action.run();
            }
        };
        tasks.add(delayed.runTaskLater(context.plugin(), ticks));
    }

    void repeat(long ticks, Runnable action) {
        tasks.add(Bukkit.getScheduler().runTaskTimer(context.plugin(), action, 1L, ticks));
    }

    int integer(String path, int fallback, int min, int max) {
        return Math.clamp(settings.getInt(path, fallback), min, max);
    }

    double number(String path, double fallback, double min, double max) {
        double value = settings.getDouble(path, fallback);
        return Double.isFinite(value) ? Math.clamp(value, min, max) : fallback;
    }

    boolean flag(String path, boolean fallback) { return settings.getBoolean(path, fallback); }

    Component message(String path, String fallback) {
        return MiniMessage.miniMessage().deserialize(settings.getString(path, fallback));
    }

    static Player attacker(EntityDamageByEntityEvent event) {
        return MatchRules.attacker(event);
    }

    static void give(Player player, ItemStack item) {
        player.getInventory().addItem(item).values().forEach(left ->
                player.getWorld().dropItemNaturally(player.getLocation(), left));
    }
}
