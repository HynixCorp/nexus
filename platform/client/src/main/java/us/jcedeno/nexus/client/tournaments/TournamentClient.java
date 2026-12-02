package us.jcedeno.nexus.client.tournaments;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.proto.v1.*;

/** Asynchronous Connect client for tournament entrants and the seasonal calendar. */
public final class TournamentClient implements AutoCloseable {
    /** Calendar transitions delivered to the lobby. */
    public static final String EVENT_START = "nexus.seasonal.event.start";
    /** Calendar transitions delivered when an event ends. */
    public static final String EVENT_END = "nexus.seasonal.event.end";

    private final ConnectTransport transport;

    /** Creates a client for a control plane or the agent relay. */
    public TournamentClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(8));
    }

    /** Lists one page of tournament summaries. */
    public CompletableFuture<ListTournamentsResponse> list(String pageToken) {
        return call("ListTournaments", ListTournamentsRequest.newBuilder().setPageToken(pageToken).build(),
            ListTournamentsResponse.parser());
    }

    /** Reads a tournament with its complete bracket. */
    public CompletableFuture<Tournament> get(String id) {
        return call("GetTournament", GetTournamentRequest.newBuilder().setTournamentId(id).build(),
            GetTournamentResponse.parser()).thenApply(GetTournamentResponse::getTournament);
    }

    /** Registers a player or the connected leader's exact party. */
    public CompletableFuture<EnterTournamentResponse> enter(UUID player, String id, boolean party) {
        return call("EnterTournament", EnterTournamentRequest.newBuilder().setPlayerUuid(player.toString())
            .setTournamentId(id).setParty(party).build(), EnterTournamentResponse.parser());
    }

    /** Confirms that an entry is participating. */
    public CompletableFuture<CheckInTournamentResponse> checkIn(UUID player, String id) {
        return call("CheckInTournament", CheckInTournamentRequest.newBuilder().setPlayerUuid(player.toString())
            .setTournamentId(id).build(), CheckInTournamentResponse.parser());
    }

    /** Requests a proxy transfer to a verified roster match or a featured spectator seat. */
    public CompletableFuture<JoinTournamentMatchResponse> join(UUID player, String id, String match, boolean spectator) {
        return call("JoinTournamentMatch", JoinTournamentMatchRequest.newBuilder().setPlayerUuid(player.toString())
            .setTournamentId(id).setMatchId(match).setSpectate(spectator).build(), JoinTournamentMatchResponse.parser());
    }

    /** Requests staff review before a result advances the bracket. */
    public CompletableFuture<DisputeTournamentMatchResponse> dispute(UUID player, String id, String match, String reason) {
        return call("DisputeTournamentMatch", DisputeTournamentMatchRequest.newBuilder().setPlayerUuid(player.toString())
            .setTournamentId(id).setMatchId(match).setReason(reason).build(), DisputeTournamentMatchResponse.parser());
    }

    /** Lists the calendar with currently active windows and shared progress. */
    public CompletableFuture<List<SeasonalEvent>> events() {
        return call("ListSeasonalEvents", ListSeasonalEventsRequest.getDefaultInstance(),
            ListSeasonalEventsResponse.parser()).thenApply(ListSeasonalEventsResponse::getEventsList);
    }

    private <R extends MessageLite> CompletableFuture<R> call(String method, MessageLite message, Parser<R> parser) {
        return transport.call("TournamentService", method, message, parser, true);
    }

    /** Closes the underlying connection pool. */
    @Override public void close() { transport.close(); }
}
