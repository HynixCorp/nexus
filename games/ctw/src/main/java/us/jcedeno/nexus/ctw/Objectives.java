package us.jcedeno.nexus.ctw;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** A colour has exactly one authoritative home, carrier, ground entity or monument. */
final class Objectives {
    static final int SLOT = 8;
    static final class Wool {
        final Side owner;
        final int index;
        UUID carrier;
        Item drop;
        long returnAt;
        boolean captured;

        Wool(Side owner, int index) { this.owner = owner; this.index = index; }
        boolean atHome() { return carrier == null && drop == null && !captured; }
        Material material() { return owner.wool(index); }
    }

    final List<Wool> all = new ArrayList<>();
    private final Arena arena;

    Objectives(Arena arena, int count) {
        this.arena = arena;
        for (Side side : Side.values()) for (int i = 0; i < count; i++) all.add(new Wool(side, i));
    }

    Wool carried(Player p) {
        return all.stream().filter(w -> p.getUniqueId().equals(w.carrier)).findFirst().orElse(null);
    }

    boolean take(Wool w, Player player, Side side) {
        if (side == w.owner || carried(player) != null || w.captured || w.carrier != null) return false;
        if (w.drop == null) arena.home(w.owner, w.index).setType(Material.AIR, false);
        else clearDrop(w);
        w.carrier = player.getUniqueId();
        player.getInventory().setItem(SLOT, ItemStack.of(w.material()));
        player.setGlowing(true);
        return true;
    }

    void release(Player p, long deadline) {
        Wool w = carried(p);
        if (w == null) return;
        clearCarrier(w, p);
        if (!arena.world.equals(p.getWorld()) || p.getY() < StrandGenerator.FLOOR - 1) {
            restore(w);
            return;
        }
        w.drop = arena.world.dropItem(p.getLocation(), ItemStack.of(w.material()));
        w.drop.setGlowing(true);
        w.drop.setPickupDelay(12);
        w.returnAt = deadline;
    }

    void capture(Wool w, Player p) {
        clearCarrier(w, p);
        w.captured = true;
    }

    private void clearCarrier(Wool w, Player p) {
        p.getInventory().setItem(SLOT, null);
        p.setGlowing(false);
        w.carrier = null;
    }

    void restore(Wool w) {
        clearDrop(w);
        arena.home(w.owner, w.index).setType(w.material(), false);
    }

    private void clearDrop(Wool w) {
        if (w.drop != null) w.drop.remove();
        w.drop = null;
    }

    int score(Side side) {
        return (int) all.stream().filter(w -> w.owner != side && w.captured).count();
    }
}
