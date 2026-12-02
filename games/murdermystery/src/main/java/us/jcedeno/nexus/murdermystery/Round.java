package us.jcedeno.nexus.murdermystery;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;
import us.jcedeno.nexus.murdermystery.RoleDraft.Role;

/** Authoritative server-side state for roles, contracts, bow ownership and round outcomes. */
final class Round {
    enum Weapon { KNIFE, BOW }
    enum Bow { NONE, DETECTIVE, GOLD, SURVIVOR }
    enum LossType { ELIMINATED, CONVERTED, RESPAWNED }
    enum Victory { LAW, MURDERERS, SURVIVORS, INFECTED, ASSASSIN, DRAW }

    record Loss(UUID player, Role role, LossType type, boolean dropBow) {}
    record Strike(UUID killer, Weapon weapon, List<Loss> losses, boolean penalty) {
        static final Strike MISS = new Strike(null, null, List.of(), false);
    }
    record Result(Victory victory, List<UUID> winners) {}

    private static final class Fighter {
        final Role original;
        Role role;
        Bow bow;
        int gold;
        boolean alive = true;
        boolean forfeited;

        Fighter(Role role) {
            this.original = role;
            this.role = role;
            this.bow = switch (role) {
                case DETECTIVE -> Bow.DETECTIVE;
                case SURVIVOR -> Bow.SURVIVOR;
                default -> Bow.NONE;
            };
        }
    }

    private final Mode mode;
    private final Map<UUID, Fighter> players = new LinkedHashMap<>();
    private final Map<UUID, UUID> targets = new LinkedHashMap<>();
    private final Map<UUID, UUID> hunters = new LinkedHashMap<>();
    private long loneSurvivorSince = -1;

    Round(Mode mode, Map<UUID, Role> roles, RandomGenerator random) {
        this.mode = mode;
        roles.forEach((id, role) -> players.put(id, new Fighter(role)));
        if (mode == Mode.ASSASSINS) {
            var circle = new ArrayList<>(roles.keySet());
            Collections.shuffle(circle, random);
            for (int i = 0; i < circle.size(); i++) {
                contract(circle.get(i), circle.get((i + 1) % circle.size()));
            }
        }
    }

    boolean alive(UUID id) {
        Fighter fighter = players.get(id);
        return fighter != null && fighter.alive;
    }

    Role role(UUID id) { return players.get(id).role; }
    Role originalRole(UUID id) { return players.get(id).original; }
    Bow bow(UUID id) { return players.get(id).bow; }
    int gold(UUID id) { return players.get(id).gold; }
    UUID target(UUID id) { return targets.get(id); }
    UUID hunter(UUID id) { return hunters.get(id); }

    long count(Role role) {
        return players.values().stream().filter(player -> player.alive && player.role == role).count();
    }

    long living() {
        return players.values().stream().filter(player -> player.alive).count();
    }

    long armedDetectives() {
        return players.values().stream().filter(player -> player.alive && player.bow == Bow.DETECTIVE).count();
    }

    boolean takeGold(UUID id, int cost) {
        Fighter player = players.get(id);
        if (!player.alive || player.role != Role.INNOCENT || player.bow == Bow.DETECTIVE || player.gold >= cost) {
            return false;
        }
        player.gold++;
        awardGoldBow(player, cost);
        return true;
    }

    boolean claimDetectiveBow(UUID id) {
        Fighter player = players.get(id);
        if (!player.alive || !player.role.law() || player.bow == Bow.DETECTIVE) {
            return false;
        }
        player.bow = Bow.DETECTIVE;
        return true;
    }

    void spentGoldBow(UUID id, int cost) {
        Fighter player = players.get(id);
        if (player.bow == Bow.GOLD) {
            player.bow = Bow.NONE;
            awardGoldBow(player, cost);
        }
    }

    private void awardGoldBow(Fighter player, int cost) {
        if (player.bow == Bow.NONE && player.gold == cost) {
            player.gold = 0;
            player.bow = Bow.GOLD;
        }
    }

    Strike hit(UUID attacker, UUID victim, Weapon weapon) {
        if (attacker.equals(victim) || !alive(attacker) || !alive(victim)) {
            return Strike.MISS;
        }
        Role source = role(attacker);
        Role destination = role(victim);
        return switch (mode) {
            case CLASSIC, DOUBLE_UP -> {
                if (weapon == Weapon.KNIFE && source == Role.MURDERER && destination.law()
                    || weapon == Weapon.BOW && source.law() && destination == Role.MURDERER) {
                    yield new Strike(attacker, weapon, List.of(eliminate(victim, false)), false);
                }
                if (weapon == Weapon.BOW && source.law() && destination.law()) {
                    yield new Strike(null, weapon, List.of(eliminate(victim, false), eliminate(attacker, false)), true);
                }
                yield Strike.MISS;
            }
            case INFECTION -> {
                if (weapon == Weapon.KNIFE && source == Role.INFECTED && destination == Role.SURVIVOR) {
                    Fighter converted = players.get(victim);
                    converted.role = Role.INFECTED;
                    converted.bow = Bow.NONE;
                    yield new Strike(attacker, weapon, List.of(new Loss(victim, destination, LossType.CONVERTED, false)), false);
                }
                if (weapon == Weapon.BOW && source == Role.SURVIVOR && destination == Role.INFECTED) {
                    yield new Strike(attacker, weapon, List.of(environment(victim)), false);
                }
                yield Strike.MISS;
            }
            case ASSASSINS -> weapon == Weapon.KNIFE && (victim.equals(target(attacker)) || victim.equals(hunter(attacker)))
                ? new Strike(attacker, weapon, List.of(eliminate(victim, false)), false) : Strike.MISS;
        };
    }

    Loss environment(UUID id) {
        return role(id) == Role.INFECTED
            ? new Loss(id, Role.INFECTED, LossType.RESPAWNED, false)
            : eliminate(id, false);
    }

    Loss forfeit(UUID id) {
        return eliminate(id, true);
    }

    private Loss eliminate(UUID id, boolean forfeit) {
        Fighter fighter = players.get(id);
        fighter.alive = false;
        fighter.forfeited = forfeit;
        UUID target = targets.remove(id);
        UUID hunter = hunters.remove(id);
        if (target != null) {
            targets.remove(hunter);
            hunters.remove(target);
            if (!hunter.equals(target)) {
                contract(hunter, target);
            }
        }
        return new Loss(id, fighter.role, LossType.ELIMINATED, fighter.bow == Bow.DETECTIVE);
    }

    private void contract(UUID hunter, UUID target) {
        targets.put(hunter, target);
        hunters.put(target, hunter);
    }

    Result outcome(long ticks, int timeLimit, int finalSurvivorWindow) {
        boolean timeout = ticks >= timeLimit;
        if (living() == 0) {
            return new Result(Victory.DRAW, List.of());
        }
        if (mode.mystery()) {
            long murderers = count(Role.MURDERER);
            if (murderers == 0 || timeout && living() > murderers) {
                return result(Victory.LAW);
            }
            return living() == murderers ? result(Victory.MURDERERS) : null;
        }
        if (mode == Mode.ASSASSINS) {
            return living() == 1 ? result(Victory.ASSASSIN) : timeout ? new Result(Victory.DRAW, List.of()) : null;
        }
        long survivors = count(Role.SURVIVOR);
        if (survivors == 0) {
            return result(Victory.INFECTED);
        }
        if (survivors == 1 && loneSurvivorSince == -1) {
            loneSurvivorSince = ticks;
        }
        return timeout || count(Role.INFECTED) == 0
            || survivors == 1 && ticks - loneSurvivorSince >= finalSurvivorWindow ? result(Victory.SURVIVORS) : null;
    }

    long survivorDeadline(int window) {
        return loneSurvivorSince < 0 ? Long.MAX_VALUE : loneSurvivorSince + window;
    }

    private Result result(Victory victory) {
        var winners = players.entrySet().stream().filter(entry -> {
            Fighter player = entry.getValue();
            return !player.forfeited && switch (victory) {
                case LAW -> player.role.law();
                case MURDERERS -> player.role == Role.MURDERER;
                case ASSASSIN -> player.alive;
                case SURVIVORS -> player.alive && player.role == Role.SURVIVOR;
                case INFECTED -> player.role == Role.INFECTED;
                case DRAW -> false;
            };
        }).map(Map.Entry::getKey).toList();
        return new Result(victory, winners);
    }
}
