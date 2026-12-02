package us.jcedeno.nexus.client.preferences;

import com.google.protobuf.ByteString;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.DeletePreferenceRequest;
import us.jcedeno.nexus.proto.v1.DeletePreferenceResponse;
import us.jcedeno.nexus.proto.v1.ListPreferencesRequest;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.proto.v1.PreferenceScope;
import us.jcedeno.nexus.proto.v1.PutPreferenceRequest;
import us.jcedeno.nexus.proto.v1.PutPreferenceResponse;

/** Asynchronous Connect client for durable player and server-group settings. */
public final class PreferencesClient implements AutoCloseable {
    private static final String SERVICE = "PreferencesService";
    private final ConnectTransport transport;

    /** Connects to a control-plane endpoint or to the pod's credential relay. */
    public PreferencesClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(5), 1 << 20);
    }

    /** Reads the workload endpoint and returns null if no credential or relay is available. */
    public static PreferencesClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return access.authorized() ? new PreferencesClient(access.url(), access.token()) : null;
    }

    /** Selects one player's namespace. The workload must currently host the player. */
    public static PreferenceScope player(UUID player, String namespace) {
        return PreferenceScope.newBuilder().setPlayerUuid(player.toString()).setNamespace(namespace).build();
    }

    /** Selects Build Battle's recent-theme history for the calling workload's server group. */
    public static PreferenceScope buildBattleHistory() {
        return PreferenceScope.newBuilder().setServerGroup(true).setNamespace("buildbattle.recent-themes").build();
    }

    /** Reads ordered documents and the current number of writable slots. */
    public CompletableFuture<ListPreferencesResponse> list(PreferenceScope scope) {
        var request = ListPreferencesRequest.newBuilder().setScope(scope).build();
        return transport.call(SERVICE, "ListPreferences", request, ListPreferencesResponse.parser(), true);
    }

    /** Creates with version zero, or updates with the last observed version. */
    public CompletableFuture<PreferenceDocument> put(PreferenceScope scope, int slot, ByteString data, long expectedVersion) {
        var request = PutPreferenceRequest.newBuilder().setScope(scope).setSlot(slot)
            .setData(data).setExpectedVersion(expectedVersion).build();
        return transport.call(SERVICE, "PutPreference", request, PutPreferenceResponse.parser(), false)
            .thenApply(PutPreferenceResponse::getDocument);
    }

    /** Deletes a document only if its version still matches. */
    public CompletableFuture<Void> delete(PreferenceScope scope, int slot, long expectedVersion) {
        var request = DeletePreferenceRequest.newBuilder().setScope(scope).setSlot(slot).setExpectedVersion(expectedVersion).build();
        return transport.call(SERVICE, "DeletePreference", request, DeletePreferenceResponse.parser(), false)
            .thenApply(ignored -> null);
    }

    @Override
    public void close() {
        transport.close();
    }
}
