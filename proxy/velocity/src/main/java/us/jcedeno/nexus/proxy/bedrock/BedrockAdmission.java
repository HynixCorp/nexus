package us.jcedeno.nexus.proxy.bedrock;

import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Maps managed backend settings to the same platform policy used for queue admission. */
public final class BedrockAdmission {
    private BedrockAdmission() {}

    /** Returns whether a verified Bedrock client may connect to this backend. */
    public static boolean allows(Server server) {
        String configured = server.getSettingsMap().get("bedrock.allowed");
        if (configured != null) return configured.equals("true");
        if (server.getKind() != ServerKind.SERVER_KIND_MINIGAME) return true;
        String mode = server.getSettingsOrDefault("game.mode", "");
        return !mode.equals("ranked") && !mode.endsWith("-ranked") && !server.getFleet().endsWith("-ranked");
    }
}
