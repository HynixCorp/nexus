package us.jcedeno.nexus.guard;

import java.util.Locale;

enum Check {
    SPEED, HOVER, STEP, NO_FALL, TIMER, REACH, AIM, ATTACK_RATE, AUTOCLICK, MULTI_TARGET,
    FAST_BREAK, FAST_PLACE, SCAFFOLD, NUKER, INVENTORY, GRIM;

    final String key = name().toLowerCase(Locale.ROOT).replace('_', '-');
}
