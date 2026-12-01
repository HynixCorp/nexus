/**
 * Transport clients for the Nexus platform.
 *
 * <ul>
 *   <li>{@code ConnectTransport} – unary Connect-protocol calls (binary protobuf over HTTP/1.1, java.net.http).</li>
 *   <li>{@code ControlPlaneClient} – typed async facade over ServerService, TemplateService,
 *       MatchmakingService and PlayerService (see /proto/nexus/v1).</li>
 *   <li>{@code AgentClient} – AgentLocalService on 127.0.0.1:9100 inside a game pod.</li>
 *   <li>{@code NexusEvents} – NATS publish/subscribe + JetStream KV for the subjects in events.proto.</li>
 * </ul>
 *
 * All calls are asynchronous ({@link java.util.concurrent.CompletableFuture}); never block the server thread.
 */
package us.jcedeno.nexus.client;
