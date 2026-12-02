package us.jcedeno.nexus.skyblock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class RealmState {
    static final int VERSION = 2;

    record Listing(long id, UUID seller, long price, int amount, String item) {}
    record Audit(long time, String action, UUID actor, UUID recipient, long listing, long coins) {}
    record Checkpoint(long revision, String inventory) {}
    record Invite(UUID island, UUID inviter, Island.Role role, long expires) {}

    int version = VERSION;
    PlotGrid grid;
    String world;
    int nextSlot = 1;
    long nextListing = 1;
    long nextCheckpoint = 1;
    Map<UUID, Island> islands = new LinkedHashMap<>();
    Map<UUID, Long> wallets = new HashMap<>();
    Map<Long, Listing> listings = new LinkedHashMap<>();
    Map<UUID, List<String>> mail = new HashMap<>();
    Map<UUID, Checkpoint> checkpoints = new HashMap<>();
    Map<UUID, Invite> invites = new HashMap<>();
    Set<UUID> starterClaims = new HashSet<>();
    List<Audit> audit = new ArrayList<>();

    RealmState() {}

    RealmState(PlotGrid grid, String world) {
        this.grid = grid;
        this.world = world;
    }

    RealmState snapshot() {
        var copy = new RealmState(grid, world);
        copy.nextSlot = nextSlot;
        copy.nextListing = nextListing;
        copy.nextCheckpoint = nextCheckpoint;
        islands.forEach((key, island) -> copy.islands.put(key, island.copy()));
        copy.wallets = Map.copyOf(wallets);
        copy.listings = new LinkedHashMap<>(listings);
        mail.forEach((player, items) -> copy.mail.put(player, List.copyOf(items)));
        copy.checkpoints = Map.copyOf(checkpoints);
        copy.invites = Map.copyOf(invites);
        copy.starterClaims = Set.copyOf(starterClaims);
        copy.audit = List.copyOf(audit);
        return copy;
    }

    int allocate() {
        if (nextSlot >= grid.capacity()) throw new IllegalStateException("SkyBlock grid is full");
        return nextSlot++;
    }

    long balance(UUID player) {
        return wallets.getOrDefault(player, 0L);
    }

    void credit(UUID player, long coins) {
        if (coins < 0) throw new IllegalArgumentException("Credit must be nonnegative");
        wallets.put(player, Math.addExact(balance(player), coins));
    }

    boolean debit(UUID player, long coins) {
        if (coins < 0) throw new IllegalArgumentException("Debit must be nonnegative");
        long balance = balance(player);
        if (balance < coins) return false;
        wallets.put(player, balance - coins);
        return true;
    }

    void deliver(UUID player, String item) {
        mail.computeIfAbsent(player, ignored -> new ArrayList<>()).add(item);
    }

    Checkpoint checkpoint(UUID player, String inventory) {
        var checkpoint = new Checkpoint(nextCheckpoint++, inventory);
        checkpoints.put(player, checkpoint);
        return checkpoint;
    }

    void log(Audit receipt, int limit) {
        audit.add(receipt);
        if (audit.size() > limit) audit.subList(0, audit.size() - limit).clear();
    }

    Listing offer(UUID actor, long price, int amount, String item, int limit) {
        if (price <= 0 || listings.values().stream().filter(listing -> listing.seller.equals(actor)).count() >= limit) {
            return null;
        }
        var listing = new Listing(nextListing++, actor, price, amount, item);
        listings.put(listing.id, listing);
        return listing;
    }

    boolean purchase(UUID buyer, long id, long expectedPrice, long now, int limit) {
        Listing listing = listings.get(id);
        if (listing == null || listing.seller.equals(buyer) || listing.price != expectedPrice
            || balance(buyer) < listing.price) {
            return false;
        }
        Math.addExact(balance(listing.seller), listing.price);
        debit(buyer, listing.price);
        credit(listing.seller, listing.price);
        listings.remove(id);
        deliver(buyer, listing.item);
        log(new Audit(now, "auction_buy", buyer, listing.seller, listing.id, listing.price), limit);
        return true;
    }

    boolean cancel(UUID seller, long id, long now, int limit) {
        Listing listing = listings.get(id);
        if (listing == null || !listing.seller.equals(seller)) return false;
        listings.remove(id);
        deliver(seller, listing.item);
        log(new Audit(now, "auction_cancel", seller, null, id, 0), limit);
        return true;
    }
}
