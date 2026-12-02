package us.jcedeno.nexus.defusal;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class DefusalRound {
    enum State { BUY, LIVE, PLANTED, COMPLETE }
    enum Site { A, B }
    enum Reason { ELIMINATION, TIME, DETONATION, DEFUSE }
    enum Change { NONE, LIVE, PLANTED, DEFUSED, INTERRUPTED, COMPLETE }
    record Result(DefusalTeam winner, Reason reason) {}
    record Channel(UUID actor, Site site, long endsAt) {}

    private final DefusalRules.Timing timing;
    private final DefusalTeam attackers;
    private final Map<UUID, DefusalTeam> roster;
    private final Set<UUID> alive;
    private State state = State.BUY;
    private UUID carrier;
    private Site site;
    private Channel channel;
    private Result result;
    private long deadline;

    DefusalRound(DefusalRules.Timing timing, DefusalTeam attackers, Map<UUID, DefusalTeam> online, long now) {
        this.timing = timing;
        this.attackers = attackers;
        roster = Map.copyOf(online);
        alive = new LinkedHashSet<>(online.keySet());
        carrier = alive.stream().filter(this::attacker).findFirst().orElse(null);
        deadline = now + timing.buy();
    }

    State state() { return state; }
    Site site() { return site; }
    Result result() { return result; }
    Channel channel() { return channel; }
    UUID carrier() { return carrier; }
    long deadline() { return deadline; }
    boolean attacker(UUID id) { return roster.get(id) == attackers; }
    boolean alive(UUID id) { return alive.contains(id); }
    boolean fighting() { return state == State.LIVE || state == State.PLANTED; }

    boolean remove(UUID player) {
        cancel(player);
        if (player.equals(carrier)) carrier = null;
        return alive.remove(player);
    }

    boolean collect(UUID player) {
        if (!alive(player) || !attacker(player) || carrier != null || state != State.LIVE) return false;
        carrier = player;
        return true;
    }

    boolean start(UUID player, Site target, boolean kit, long now) {
        if (channel != null || !alive(player) || now >= deadline || target == null) return false;
        if (state == State.LIVE && player.equals(carrier)) {
            channel = new Channel(player, target, now + timing.plant());
        } else if (state == State.PLANTED && target == site && !attacker(player)) {
            channel = new Channel(player, target, now + (kit ? timing.kitDefuse() : timing.defuse()));
        }
        return channel != null;
    }

    boolean cancel(UUID player) {
        if (channel == null || !channel.actor().equals(player)) return false;
        channel = null;
        return true;
    }

    Change tick(long now, Predicate<Channel> valid) {
        if (state == State.COMPLETE) return Change.NONE;
        if (state == State.BUY) {
            if (now < deadline) return Change.NONE;
            state = State.LIVE;
            deadline = now + timing.live();
            return Change.LIVE;
        }
        if (now >= deadline) {
            return state == State.PLANTED ? finish(attackers, Reason.DETONATION) : finish(attackers.other(), Reason.TIME);
        }
        if (state == State.LIVE && alive.stream().noneMatch(this::attacker)) return finish(attackers.other(), Reason.ELIMINATION);
        if (alive.stream().allMatch(this::attacker)) return finish(attackers, Reason.ELIMINATION);
        if (channel == null) return Change.NONE;
        if (!valid.test(channel)) {
            channel = null;
            return Change.INTERRUPTED;
        }
        if (now < channel.endsAt()) return Change.NONE;
        site = channel.site();
        channel = null;
        if (state == State.PLANTED) {
            finish(attackers.other(), Reason.DEFUSE);
            return Change.DEFUSED;
        }
        carrier = null;
        state = State.PLANTED;
        deadline = now + timing.fuse();
        return Change.PLANTED;
    }

    private Change finish(DefusalTeam winner, Reason reason) {
        result = new Result(winner, reason);
        state = State.COMPLETE;
        channel = null;
        return Change.COMPLETE;
    }
}
