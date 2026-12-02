package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Snowball;
import org.bukkit.event.player.PlayerInteractEvent;

/** Fast team snowball combat with instant respawns and a temporary killstreak boost. */
final class Paintball extends RespawningGame {
    private final Material floor;
    private final Material cover;
    private final int spacing;
    private final long duration;
    private final int limit;
    private final int cooldown;
    private final int streakLimit;
    private final int streakCooldown;
    private final int streakDuration;
    private final Map<UUID, Integer> teams = new HashMap<>();
    private final Map<UUID, Integer> streaks = new HashMap<>();
    private final Map<UUID, Long> boost = new HashMap<>();
    private final Map<UUID, Long> nextShot = new HashMap<>();
    private final Map<Snowball, Long> shots = new HashMap<>();
    private final int[] teamKills = new int[2];

    Paintball(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.PAINTBALL, random);
        var settings = match.settings;
        floor = settings.material("arcade.paintball.floor", true);
        cover = settings.material("arcade.paintball.cover", true);
        spacing = settings.integer("arcade.paintball.cover-spacing", 3, 12);
        duration = settings.ticks("arcade.paintball.duration-seconds", 2, 600);
        limit = settings.integer("arcade.paintball.kill-limit", 1, 200);
        cooldown = settings.integer("arcade.paintball.shot-cooldown-ticks", 2, 100);
        streakLimit = settings.integer("arcade.paintball.streak-kills", 1, 50);
        streakCooldown = settings.integer("arcade.paintball.streak-cooldown-ticks", 1, cooldown);
        streakDuration = settings.integer("arcade.paintball.streak-duration-ticks", 10, 600);
    }

    @Override void build() {
        floor(floor, radius, -radius, radius);
        walls(cover, 3);
        cover(cover, spacing);
    }

    @Override void start() {
        var shuffled = new ArrayList<>(players());
        Collections.shuffle(shuffled, random);
        for (int i = 0; i < shuffled.size(); i++) {
            Player player = shuffled.get(i);
            teams.put(player.getUniqueId(), i % 2);
            spawn(player);
            tell(player, i % 2 == 0 ? "red-team" : "blue-team");
        }
    }

    @Override void spawn(Player player) {
        UUID id = player.getUniqueId();
        boolean red = teams.get(id) == 0;
        match.spawn(player, inward((red ? -1 : 1) * (radius - 1), random.nextInt(-radius + 2, radius - 1)));
        player.getInventory().setItem(0, item(player, Material.SNOWBALL, "snowball"));
        player.getInventory().setHelmet(item(player, red ? Material.RED_CONCRETE : Material.BLUE_CONCRETE,
            red ? "red-helmet" : "blue-helmet"));
        streaks.remove(id);
        boost.remove(id);
        protect(player);
    }

    @Override void play() {
        for (Iterator<Map.Entry<Snowball, Long>> iterator = shots.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            if (entry.getValue() <= tick || !entry.getKey().isValid()) {
                arena.remove(entry.getKey());
                iterator.remove();
            }
        }
        if (tick % 20 == 0) {
            players().forEach(player -> action(player, "score", ArcadeMatch.number("red_score", teamKills[0]),
                ArcadeMatch.number("blue_score", teamKills[1]), ArcadeMatch.number("limit", limit)));
        }
    }

    @Override void use(Player player, PlayerInteractEvent event) {
        if (event.getAction().isRightClick()) {
            useOnEntity(player);
        }
    }

    @Override void useOnEntity(Player player) {
        UUID id = player.getUniqueId();
        if (player.getInventory().getItemInMainHand().getType() != Material.SNOWBALL
            || nextShot.getOrDefault(id, 0L) > tick) {
            return;
        }
        nextShot.put(id, tick + (boost.getOrDefault(id, 0L) > tick ? streakCooldown : cooldown));
        Snowball ball = player.launchProjectile(Snowball.class, player.getEyeLocation().getDirection().multiply(1.85));
        if (ball.isValid()) {
            shots.put(ball, tick + 70);
        }
        player.playSound(player, Sound.ENTITY_SNOWBALL_THROW, 0.4f, 1.3f);
    }

    @Override void projectile(Projectile projectile, Player victim) {
        if (!(projectile instanceof Snowball ball) || shots.remove(ball) == null
            || !(ball.getShooter() instanceof Player shooter) || victim == null || !playing(shooter) || !playing(victim)
            || protectedFromHit(victim)) {
            return;
        }
        UUID source = shooter.getUniqueId();
        int side = teams.get(source);
        if (side == teams.get(victim.getUniqueId())) {
            return;
        }
        death(victim, shooter, false);
        stat(source, "kills");
        performance.merge(source, 1, Integer::sum);
        teamKills[side]++;
        if (streaks.merge(source, 1, Integer::sum) % streakLimit == 0) {
            boost.put(source, tick + streakDuration);
            tell(shooter, "streak");
        }
        spawn(victim);
        announce("tagged", ArcadeMatch.name(shooter.getName()),
            net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed("victim", victim.getName()));
        checkOutcome();
    }

    @Override void checkOutcome() {
        boolean red = active.stream().anyMatch(id -> teams.get(id) == 0);
        boolean blue = active.stream().anyMatch(id -> teams.get(id) == 1);
        int winner = RoundRules.leadingSide(teamKills[0], teamKills[1], limit, tick >= duration, red, blue);
        if (winner != -2) {
            finish(active.stream().filter(id -> teams.get(id) == winner).toList());
        }
    }
}
