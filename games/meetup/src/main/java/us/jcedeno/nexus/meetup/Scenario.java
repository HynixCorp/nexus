package us.jcedeno.nexus.meetup;

import org.bukkit.Material;

/** One arena modifier selected for the round. */
enum Scenario {
    NO_CLEAN(Material.SHIELD),
    BOWLESS(Material.BOW),
    RODLESS(Material.FISHING_ROD),
    FIRELESS(Material.LAVA_BUCKET),
    SOUP(Material.MUSHROOM_STEW),
    ABSORPTIONLESS(Material.GOLDEN_APPLE),
    TIME_BOMB(Material.TNT),
    DOUBLE_HEALTH(Material.TOTEM_OF_UNDYING);

    final Material icon;

    Scenario(Material icon) {
        this.icon = icon;
    }

    String key() {
        return "meetup.scenario." + name().toLowerCase(java.util.Locale.ROOT);
    }

    boolean blocks(Material item) {
        return switch (this) {
            case BOWLESS -> switch (item) {
                case BOW, CROSSBOW, ARROW, SPECTRAL_ARROW, TIPPED_ARROW -> true;
                default -> false;
            };
            case RODLESS -> item == Material.FISHING_ROD;
            case FIRELESS -> item == Material.LAVA_BUCKET || item == Material.FLINT_AND_STEEL
                || item == Material.FIRE_CHARGE;
            default -> false;
        };
    }
}
