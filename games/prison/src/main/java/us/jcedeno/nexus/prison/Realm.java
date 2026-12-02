package us.jcedeno.nexus.prison;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Consumer;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Paper-thread-owned ledger. Listings escrow virtual ore, so vanilla inventory never participates in a trade. */
final class Realm {
    static final int VERSION = 2;
    int version = VERSION;
    int nextDeed = 1;
    long nextListing = 1;
    Map<UUID, Miner> players = new LinkedHashMap<>();
    Map<Long, Lot> listings = new LinkedHashMap<>();
    List<Sale> sales = new ArrayList<>();
    transient long revision;
    private final transient Set<UUID> changedPlayers = new HashSet<>();
    private final transient Set<Long> changedListings = new HashSet<>();
    private transient int savedSales;

    enum Upgrade { EFFICIENCY, FORTUNE, WIND, MULTIPLIER, BACKPACK }
    static final class Miner implements Cloneable {
        transient UUID owner;
        String name = "";
        int rank, prestige, bag, deed;
        int efficiency, fortune, wind, multiplier, backpack;
        boolean autosell;
        long balance, blocksMined, rankups, sessions, lastReportedHour = -1;

        int level(Upgrade kind) {
            return switch (kind) {
                case EFFICIENCY -> efficiency;
                case FORTUNE -> fortune;
                case WIND -> wind;
                case MULTIPLIER -> multiplier;
                case BACKPACK -> backpack;
            };
        }

        Miner copy() {
            try { return (Miner) super.clone(); }
            catch (CloneNotSupportedException impossible) { throw new AssertionError(impossible); }
        }
    }

    record Lot(long id, UUID seller, int ore, long price) {}
    record Sale(Lot lot, UUID buyer, long epochMillis) {}

    static final class Refused extends RuntimeException {
        final String key;
        Refused(String key) { super(key); this.key = key; }
    }

    Miner join(UUID id, String name) {
        var miner = players.computeIfAbsent(id, ignored -> new Miner());
        miner.owner = id;
        miner.name = name;
        miner.sessions++;
        changed(miner);
        return miner;
    }

    boolean recordActiveSession(Miner miner, long connectedNanos, long hour, Rules rules) {
        if (connectedNanos < java.time.Duration.ofMinutes(rules.sessionMinutes()).toNanos()
            || hour <= miner.lastReportedHour) return false;
        miner.lastReportedHour = hour;
        changed(miner);
        return true;
    }

    void mine(Miner m, int tier, Rules r) {
        int yield = (tier + 1) * (m.fortune + 1);
        if (m.autosell) {
            m.balance = Math.addExact(m.balance, r.proceeds(yield, m.multiplier));
        } else {
            int free = capacity(m, r) - m.bag;
            if (free <= 0) throw new Refused("full");
            m.bag += Math.min(free, yield);
        }
        m.blocksMined++;
        changed(m);
    }

    long sell(Miner m, Rules r) {
        if (m.bag == 0) throw new Refused("empty");
        long price = r.proceeds(m.bag, m.multiplier);
        m.balance = Math.addExact(m.balance, price);
        m.bag = 0;
        changed(m);
        return price;
    }

    static int capacity(Miner m, Rules r) { return (m.backpack + 1) * r.capacity(); }

    private static void spend(Miner m, long cost) {
        if (m.balance < cost) throw new Refused("funds");
        m.balance -= cost;
    }

    void rankup(Miner m, Rules r) {
        if (m.rank == 25) throw new Refused("last-rank");
        spend(m, (long)(m.rank + 1) * r.rankBase());
        m.rank++;
        m.rankups++;
        changed(m);
    }

    void prestige(UUID id) {
        var m = players.get(id);
        if (m.rank != 25) throw new Refused("need-z");
        if (listings.values().stream().anyMatch(l -> l.seller.equals(id))) throw new Refused("open-lots");
        m.prestige++;
        m.rank = m.bag = m.efficiency = m.fortune = m.wind = m.multiplier = m.backpack = m.deed = 0;
        m.balance = 0;
        changed(m);
    }

    void upgrade(Miner m, Upgrade kind, Rules r) {
        int level = m.level(kind);
        if (level >= r.maxUpgrade()) throw new Refused("max-level");
        spend(m, (long)(level + 1) * r.upgradeBase());
        switch (kind) {
            case EFFICIENCY -> m.efficiency++;
            case FORTUNE -> m.fortune++;
            case WIND -> m.wind++;
            case MULTIPLIER -> m.multiplier++;
            case BACKPACK -> m.backpack++;
        }
        changed(m);
    }

    void buyDeed(Miner m, Rules r) {
        if (m.deed != 0) throw new Refused("owned");
        if (nextDeed >= 1000000) throw new Refused("limit");
        spend(m, r.deedPrice());
        m.deed = nextDeed++;
        changed(m);
    }

    Lot list(UUID seller, int ore, long price, Rules r) {
        var m = players.get(seller);
        if (ore <= 0 || price <= 0 || price > 1000000000000L || ore > m.bag) throw new Refused("lot-terms");
        if (listings.values().stream().filter(l -> l.seller.equals(seller)).count() >= r.maxListings())
            throw new Refused("limit");
        var lot = new Lot(nextListing++, seller, ore, price);
        listings.put(lot.id, lot);
        changedListings.add(lot.id);
        m.bag -= ore;
        changed(m);
        return lot;
    }

    Lot take(UUID buyer, long id, Rules r, boolean cancel) {
        var lot = listings.get(id);
        if (lot == null || cancel != lot.seller.equals(buyer)) throw new Refused("lot-unavailable");
        var m = players.get(buyer);
        if (capacity(m, r) - m.bag < lot.ore) throw new Refused("full");
        if (!cancel) {
            var seller = players.get(lot.seller);
            long proceeds = Math.addExact(seller.balance, lot.price);
            spend(m, lot.price);
            seller.balance = proceeds;
            changedPlayers.add(lot.seller);
            sales.add(new Sale(lot, buyer, System.currentTimeMillis()));
        }
        m.bag += lot.ore;
        listings.remove(id);
        changedListings.add(id);
        changed(m);
        return lot;
    }

    void validate() throws IOException {
        if (nextDeed < 1 || nextListing < 1) throw new IOException("Invalid Prison allocation counters");
        var deeds = new HashSet<Integer>();
        for (var m : players.values()) {
            if (m == null || m.name == null || m.rank < 0 || m.rank > 25 || m.deed < 0 || m.deed >= nextDeed ||
                m.balance < 0 || m.bag < 0 || m.prestige < 0 || m.sessions < 0 || m.rankups < 0 || m.blocksMined < 0 ||
                m.deed != 0 && !deeds.add(m.deed)) throw new IOException("Invalid Prison miner");
            for (var kind : Upgrade.values()) if (m.level(kind) < 0 || m.level(kind) > 5)
                throw new IOException("Invalid Prison upgrade level");
        }
        var used = new HashSet<Long>();
        for (var entry : listings.entrySet()) {
            var lot = entry.getValue();
            if (!validLot(lot) || lot.id != entry.getKey() || !used.add(lot.id)) throw new IOException("Invalid Prison escrow");
        }
        for (var sale : sales) {
            if (sale == null || !validLot(sale.lot) || !players.containsKey(sale.buyer) ||
                sale.buyer.equals(sale.lot.seller) || !used.add(sale.lot.id))
                throw new IOException("Invalid Prison sale");
        }
    }

    private boolean validLot(Lot lot) {
        return lot != null && lot.id > 0 && lot.id < nextListing && lot.price > 0 && lot.ore > 0 &&
            players.containsKey(lot.seller);
    }

    void changed(Miner miner) {
        changedPlayers.add(miner.owner);
        revision++;
    }

    /** Seeds the writer on its IO thread at load, before publishing the live realm to Paper. */
    Realm writerCopy() {
        var copy = new Realm();
        players.forEach((id, miner) -> {
            miner.owner = id;
            copy.players.put(id, miner.copy());
        });
        copy.listings.putAll(listings);
        copy.sales.addAll(sales);
        savedSales = sales.size();
        copy.nextDeed = nextDeed;
        copy.nextListing = nextListing;
        return copy;
    }

    /** Copies only records touched since the previous save, even on a realm with years of trade history. */
    Consumer<Realm> drainChanges() {
        var miners = new LinkedHashMap<UUID, Miner>();
        changedPlayers.forEach(id -> miners.put(id, players.get(id).copy()));
        var lots = new LinkedHashMap<Long, Lot>();
        changedListings.forEach(id -> lots.put(id, listings.get(id)));
        var transactions = List.copyOf(sales.subList(savedSales, sales.size()));
        int deed = nextDeed;
        long listing = nextListing;
        long generation = revision;
        changedPlayers.clear();
        changedListings.clear();
        savedSales = sales.size();
        return target -> {
            target.players.putAll(miners);
            lots.forEach((id, lot) -> {
                if (lot == null) target.listings.remove(id);
                else target.listings.put(id, lot);
            });
            target.sales.addAll(transactions);
            target.nextDeed = deed;
            target.nextListing = listing;
            target.revision = generation;
        };
    }
}
