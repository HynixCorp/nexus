package us.jcedeno.nexus.tntgames;

import java.util.Arrays;
import java.util.List;

enum TntMode {
    TNT_RUN("tntrun"), TNT_TAG("tnttag"), BOW_SPLEEF("bowspleef"),
    SPLEEF("spleef"), SPLEGG("splegg"), PVP_RUN("pvprun");

    final String id;

    TntMode(String id) {
        this.id = id;
    }

    boolean running() {
        return this == TNT_RUN || this == PVP_RUN;
    }

    static List<String> ids() {
        return Arrays.stream(values()).map(mode -> mode.id).toList();
    }

    static TntMode parse(String id) {
        return Arrays.stream(values()).filter(mode -> mode.id.equals(id)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown TNT Games mode: " + id));
    }
}
