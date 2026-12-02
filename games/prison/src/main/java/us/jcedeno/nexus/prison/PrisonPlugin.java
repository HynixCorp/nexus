package us.jcedeno.nexus.prison;

import com.google.protobuf.ByteString;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Breeze;
import org.bukkit.entity.Player;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.core.status.SessionReporter;

/** Persistent Paper realm. Gameplay and balances live exclusively in this server's snapshot. */
public class PrisonPlugin extends JavaPlugin implements Listener {
    Rules rules;
    Realm realm;
    Mines mines;
    SessionReporter reporter;
    ProgressionClient progression;
    private RealmStore store;
    private PaperPreferences.Watch preferences;
    private final Map<UUID, Component> tags = new ConcurrentHashMap<>();
    private final Set<UUID> editedDuringRead = new HashSet<>();
    private final Map<UUID, Long> connectedAt = new HashMap<>();
    private final Map<UUID, Long> windReady = new HashMap<>();
    private long globalWindReady;
    private NamespacedKey ownerKey;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        rules = Rules.load(getConfig(), api.context().settings());
        ownerKey = new NamespacedKey(this, "pick-owner");
        mines = new Mines(this, rules, getServer().getWorlds().getFirst());
        reporter = SessionReporter.start(this);
        if (!api.standalone()) progression = ProgressionClient.fromEnvironment(System.getenv());
        var commands = new PrisonCommands(this);
        registerCommand("prison", (sender, args) -> {
            if (sender.getSender() instanceof Player p) commands.run(p, args);
        });
        getServer().getPluginManager().registerEvents(this, this);
        store = new RealmStore(getDataFolder().toPath().resolve("realm.json"), getLogger());
        store.load().whenComplete((loaded, error) -> {
            if (!isEnabled()) return;
            getServer().getScheduler().runTask(this, () -> {
                if (error != null) {
                    getLogger().log(Level.SEVERE, "Prison ledger could not be loaded; gameplay locked", error);
                    return;
                }
                realm = loaded;
                getServer().getOnlinePlayers().forEach(this::join);
                var service = getServer().getServicesManager().load(PaperPreferences.class);
                if (service != null) {
                    preferences = service.watch(this, "prison.autosell", (p, state) -> {
                        var m = realm.players.get(p.getUniqueId());
                        if (m == null) return;
                        if (editedDuringRead.remove(p.getUniqueId())) {
                            syncAutosell(p, m);
                            return;
                        }
                        if (state.getDocumentsCount() == 0) return;
                        String value = state.getDocuments(0).getData().toStringUtf8();
                        if (value.equals("true") || value.equals("false")) {
                            m.autosell = Boolean.parseBoolean(value);
                            realm.changed(m);
                        }
                    }, (p, failure) -> getLogger().fine("Using realm autosell preference for " + p.getUniqueId()));
                }
                getServer().getScheduler().runTaskTimer(this, mines::advance, 1, 1);
                getServer().getScheduler().runTaskTimer(this, () -> store.checkpoint(realm), rules.saveTicks(), rules.saveTicks());
            });
        });
    }

    /** Includes uncheckpointed Prison activity in an online snapshot. */
    @EventHandler public void prepareSnapshot(SnapshotPrepareEvent event) {
        event.flush(() -> {
            if (realm == null) throw new IllegalStateException("Prison ledger unavailable");
            return store.checkpointForSnapshot(realm);
        });
    }

    @Override public void onDisable() {
        if (preferences != null) preferences.close();
        if (mines != null) mines.close();
        if (progression != null) progression.close();
        if (store != null) store.close(realm);
    }

    void toggle(Player p, Realm.Miner m) {
        m.autosell = !m.autosell;
        realm.changed(m);
        if (preferences != null) {
            if (preferences.snapshot(p).isPresent()) syncAutosell(p, m);
            else editedDuringRead.add(p.getUniqueId());
        }
        tell(p, m.autosell ? "autosell-on" : "autosell-off");
    }

    private void syncAutosell(Player p, Realm.Miner m) {
        UUID id = p.getUniqueId();
        preferences.save(p, 0, ByteString.copyFromUtf8(Boolean.toString(m.autosell))).exceptionally(err -> {
            getLogger().warning("Could not sync autosell preference for " + id);
            return null;
        });
    }

    Component text(Player p, String key, Object... values) {
        var placeholders = new TagResolver[values.length / 2];
        for (int i = 0; i < placeholders.length; i++)
            placeholders[i] = Placeholder.unparsed(values[i*2].toString(), values[i*2+1].toString());
        return NexusApi.get().messages().translate(p, "nexusprison:prison." + key, placeholders);
    }

    void tell(Player p, String key, Object... values) { p.sendMessage(text(p, key, values)); }

    private void join(Player p) {
        var m = realm.join(p.getUniqueId(), p.getName());
        connectedAt.put(p.getUniqueId(), System.nanoTime());
        refreshTag(p, m);
        p.setGameMode(GameMode.SURVIVAL);
        pick(p, m);
        mines.visit(p, m.rank);
        tell(p, "welcome");
    }

    void refreshTag(Player p, Realm.Miner m) {
        if (m.prestige > 0) tags.put(p.getUniqueId(), text(p, "tag", "level", m.prestige));
    }

    void pick(Player p, Realm.Miner m) {
        var inv = p.getInventory();
        var item = ItemStack.of(Material.DIAMOND_PICKAXE);
        item.editMeta(meta -> {
            meta.displayName(text(p, "pick"));
            meta.setUnbreakable(true);
            meta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, p.getUniqueId().toString());
        });
        if (m.efficiency > 0) item.addEnchantment(Enchantment.EFFICIENCY, m.efficiency);
        if (m.fortune > 0) item.addUnsafeEnchantment(Enchantment.FORTUNE, m.fortune);
        for (int slot = 0; slot < inv.getSize(); slot++) {
            var old = inv.getItem(slot);
            if (ownsPick(p, old)) { inv.setItem(slot, item); return; }
        }
        if (!inv.addItem(item).isEmpty()) tell(p, "inventory-full");
    }

    private boolean ownsPick(Player p, ItemStack item) {
        return item != null && item.getType() == Material.DIAMOND_PICKAXE && p.getUniqueId().toString()
            .equals(item.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING));
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) { if (realm != null) join(e.getPlayer()); }
    @EventHandler public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        mines.leave(id);
        connectedAt.remove(id);
        windReady.remove(id);
        editedDuringRead.remove(id);
        tags.remove(id);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        var tag = tags.get(event.getPlayer().getUniqueId());
        if (tag == null) return;
        var previous = event.renderer();
        event.renderer((speaker, name, message, viewer) -> previous.render(speaker, tag.append(name), message, viewer));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void dig(BlockBreakEvent e) {
        e.setCancelled(true);
        var p = e.getPlayer();
        var id = p.getUniqueId();
        var shaft = mines.current(id);
        if (realm == null || shaft == null || shaft.cycle.locked() || !shaft.inside(e.getBlock())
            || e.getBlock().getType().isAir() || !ownsPick(p, p.getInventory().getItemInMainHand())) return;
        var m = realm.players.get(id);
        if (!shaft.permits(m)) return;
        var pick = p.getInventory().getItemInMainHand();
        if (pick.getEnchantmentLevel(Enchantment.EFFICIENCY) != m.efficiency ||
            pick.getEnchantmentLevel(Enchantment.FORTUNE) != m.fortune) {
            // An old pick retrieved after prestige must use the current owner's levels.
            pick.removeEnchantment(Enchantment.EFFICIENCY);
            pick.removeEnchantment(Enchantment.FORTUNE);
            if (m.efficiency > 0) pick.addEnchantment(Enchantment.EFFICIENCY, m.efficiency);
            if (m.fortune > 0) pick.addUnsafeEnchantment(Enchantment.FORTUNE, m.fortune);
            return;
        }
        try { realm.mine(m, shaft.tier(), rules); }
        catch (Realm.Refused refused) { tell(p, refused.key); return; }
        e.getBlock().setType(Material.AIR, false);
        shaft.cycle.mined();
        Long joined = connectedAt.get(id);
        long hour = java.time.Instant.now().getEpochSecond() / 3600;
        if (joined != null && realm.recordActiveSession(m, System.nanoTime() - joined, hour, rules))
            reporter.add(id, "active_sessions", 1);
        if (m.blocksMined % 100 == 0) reporter.add(id, "blocks_mined", 1);
        if (mines.tick >= globalWindReady && mines.tick >= windReady.getOrDefault(id, 0L)
            && rules.windProc(m.wind, ThreadLocalRandom.current().nextInt(100))) {
            var projectile = p.launchProjectile(WindCharge.class);
            NexusApi.get().cosmetics().projectile(p, projectile);
            globalWindReady = mines.tick + rules.globalCooldown();
            windReady.put(id, mines.tick + rules.windCooldown());
        }
    }

    @EventHandler public void move(PlayerMoveEvent e) {
        if (!e.hasChangedBlock()) return;
        var s = mines.current(e.getPlayer().getUniqueId());
        if (s != null && (!s.onDeck(e.getTo()) || s.cycle.locked() && s.overPit(e.getTo().getBlockX(), e.getTo().getBlockZ())))
            e.setTo(s.landing());
    }

    @EventHandler public void respawn(PlayerRespawnEvent e) {
        var p = e.getPlayer();
        var shaft = mines.current(p.getUniqueId());
        if (shaft != null) e.setRespawnLocation(shaft.landing());
    }

    @EventHandler public void death(PlayerDeathEvent e) {
        e.setKeepInventory(true);
        e.getDrops().clear();
        NexusApi.get().cosmetics().death(e.getPlayer(), e.getPlayer().getLocation());
    }

    @EventHandler public void guardian(EntityDeathEvent e) {
        if (!(e.getEntity() instanceof Breeze b) || !mines.isGuardian(b)) return;
        e.getDrops().clear();
        var killer = b.getKiller();
        if (killer != null && mines.current(killer.getUniqueId()) != null && mines.current(killer.getUniqueId()).id == Mines.TRIAL) {
            e.getDrops().add(ItemStack.of(Material.OMINOUS_TRIAL_KEY));
            tell(killer, "key");
        }
    }

    @EventHandler(ignoreCancelled = true) public void interact(PlayerInteractEvent e) {
        if (e.getClickedBlock() == null || e.getClickedBlock().getType() != Material.VAULT) return;
        var s = mines.current(e.getPlayer().getUniqueId());
        if (s == null || s.id != Mines.TRIAL || s.cycle.locked() || !s.onDeck(e.getClickedBlock().getLocation()))
            e.setCancelled(true);
    }
    @EventHandler public void teleport(PlayerTeleportEvent e) {
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL ||
            e.getCause() == PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT) e.setCancelled(true);
    }
    @EventHandler public void build(BlockPlaceEvent e) { e.setCancelled(true); }
    @EventHandler public void explode(EntityExplodeEvent e) { e.blockList().clear(); }
    @EventHandler public void explode(BlockExplodeEvent e) { e.blockList().clear(); }
    @EventHandler public void empty(PlayerBucketEmptyEvent e) { e.setCancelled(true); }
    @EventHandler public void portal(PlayerPortalEvent e) { e.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent e) {
        if (ownsPick(e.getPlayer(), e.getItemDrop().getItemStack())) e.setCancelled(true);
    }
    @EventHandler public void pvp(EntityDamageByEntityEvent e) {
        if (e.getEntity() instanceof Player && (e.getDamager() instanceof Player ||
            e.getDamager() instanceof org.bukkit.entity.Projectile projectile && projectile.getShooter() instanceof Player))
            e.setCancelled(true);
    }
    @EventHandler public void damage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p) {
            var s = mines.current(p.getUniqueId());
            if (s == null || s.id != Mines.TRIAL || s.cycle.locked()) e.setCancelled(true);
        }
    }
}
