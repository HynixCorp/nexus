package us.jcedeno.nexus.defusal;

import java.util.HashSet;
import java.util.Set;

final class DefusalLoadout {
    private final Set<String> purchased = new HashSet<>();
    private String weapon = "rivet";
    private int ammo;
    private int burst;
    private long nextShot;
    private long reloadAt;
    private long lastShot;

    DefusalLoadout(DefusalRules.Weapon starter) {
        ammo = starter.magazine();
    }

    boolean owned(String item) { return purchased.contains(item); }
    void add(String item) { purchased.add(item); }
    String weapon() { return weapon; }
    int ammo() { return ammo; }
    int burst() { return burst; }

    void equip(String id, DefusalRules.Weapon settings) {
        weapon = id;
        ammo = settings.magazine();
    }

    boolean reload(DefusalRules.Weapon settings, long now) {
        if (reloadAt != 0 || ammo == settings.magazine()) return false;
        reloadAt = now + settings.reload();
        return true;
    }

    void tick(DefusalRules.Weapon settings, long now) {
        if (reloadAt == 0 || now < reloadAt) return;
        ammo = settings.magazine();
        reloadAt = 0;
        burst = 0;
    }

    boolean fire(DefusalRules.Weapon settings, long now) {
        if (reloadAt != 0 || ammo <= 0 || now < nextShot) return false;
        burst = now - lastShot > settings.cooldown() * 2L ? 0 : Math.min(6, burst + 1);
        lastShot = now;
        nextShot = now + settings.cooldown();
        ammo--;
        return true;
    }
}
