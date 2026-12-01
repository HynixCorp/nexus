package us.jcedeno.nexus.hungergames;

import java.util.*;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.gui.*;
import us.jcedeno.nexus.game.participant.Participant;
import static us.jcedeno.nexus.hungergames.Match.tag;

/** Spectator shop. Resolve the recipient and recheck the purchase at click time. */
final class Sponsors {
    private final Match match;
    private final Map<UUID, SponsorAccount> accounts = new HashMap<>();

    Sponsors(Match match) { this.match = match; }

    private boolean eligible(Player p) {
        return p.isOnline() && match.playing() && match.session.spectators().isSpectator(p);
    }

    int balance(Player p) { return account(p).balance(); }

    void watch(Player p) {
        if (eligible(p)) account(p).watch(match.rules.earnInterval(), match.rules.earnPoints(), match.rules.pointCap());
    }

    private SponsorAccount account(Player p) {
        return accounts.computeIfAbsent(p.getUniqueId(), ignored -> new SponsorAccount());
    }

    void open(Player p) {
        if (!eligible(p)) {
            p.sendMessage(match.text(p, "spectators-only"));
            return;
        }
        var targets = match.session.alive().stream().filter(target -> target.player().isPresent()).toList();
        var title = match.text(p, "sponsor-title", tag("points", account(p).balance()));
        match.api.menus().open(p, new Menu(title, Math.max(1, Math.ceilDiv(targets.size(), 9))) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (Participant target : targets) {
                    var icon = ItemStack.of(Material.PLAYER_HEAD);
                    icon.editMeta(meta -> meta.displayName(match.text(p, "recipient", tag("name", target.name()))));
                    view.set(slot++, icon, click -> parcels(click.player(), target));
                }
            }
        });
    }

    private void parcels(Player p, Participant target) {
        var title = match.text(p, "parcel-title", tag("name", target.name()));
        match.api.menus().open(p, new Menu(title, Math.ceilDiv(match.loot.parcels.size(), 9)) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (var parcel : match.loot.parcels) {
                    var icon = ItemStack.of(parcel.material(), parcel.amount());
                    icon.editMeta(meta -> meta.lore(List.of(match.text(p, "cost", tag("price", parcel.price())))));
                    view.set(slot++, icon, click -> {
                        view.close();
                        purchase(click.player(), target, parcel);
                    });
                }
            }
        });
    }

    private void purchase(Player p, Participant target, LootCatalog.Parcel parcel) {
        Player recipient = target.player().orElse(null);
        if (!eligible(p) || recipient == null || !match.alive(recipient) || recipient.isDead()) {
            p.sendMessage(match.text(p, "gone"));
            return;
        }
        if (!account(p).buy(parcel.price(), match.clock.elapsed(), match.rules.cooldown())) {
            p.sendMessage(match.text(p, "declined", tag("points", account(p).balance())));
            return;
        }
        var leftovers = recipient.getInventory().addItem(ItemStack.of(parcel.material(), parcel.amount()));
        leftovers.values().forEach(item -> recipient.getWorld().dropItemNaturally(recipient.getLocation(), item));
        match.session.stat(p.getUniqueId(), "sponsors", 1);
        match.session.stat(recipient.getUniqueId(), "sponsors_received", 1);
        recipient.sendMessage(match.text(recipient, "received", tag("name", p.getName())));
        p.sendMessage(match.text(p, "sent", tag("name", recipient.getName())));
    }
}
