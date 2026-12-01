package us.jcedeno.nexus.lobby;

import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.testing.FakeControlPlaneClient;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.core.NexusApi;

/** Selects the platform transport, with local fixtures when Paper runs standalone. */
record LobbyBackend(ControlPlaneClient rpc, NexusEvents events, boolean standalone) implements AutoCloseable {
    static LobbyBackend connect(NexusApi api) {
        if (api.standalone()) {
            FakeNexusEvents events = new FakeNexusEvents();
            return new LobbyBackend(new FakeControlPlaneClient(events), events, true);
        }
        return new LobbyBackend(api.controlPlane(), api.events(), false);
    }

    @Override
    public void close() {
        if (standalone) {
            try {
                rpc.close();
            } finally {
                events.close();
            }
        }
    }
}
