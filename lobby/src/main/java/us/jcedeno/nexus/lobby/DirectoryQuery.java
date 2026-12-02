package us.jcedeno.nexus.lobby;

import java.util.ArrayList;
import java.util.List;
import us.jcedeno.nexus.proto.v1.ListServersRequest;
import us.jcedeno.nexus.proto.v1.PageRequest;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.proto.v1.ServerPhase;

/** Server-side filters and opaque cursors for three server discovery surfaces. */
final class DirectoryQuery {
    enum Scope { PUBLIC, PERSONAL, SPECTATE }

    enum Sort {
        PLAYERS("players_desc"), NEWEST("created_desc"), NAME("name_asc");

        private final String orderBy;
        Sort(String orderBy) { this.orderBy = orderBy; }

        Sort next() { return values()[(ordinal() + 1) % values().length]; }
    }

    private final Scope scope;
    private final List<String> cursors = new ArrayList<>(List.of(""));
    private Sort sort = Sort.PLAYERS;
    private String game = "";
    private String search = "";

    DirectoryQuery(Scope scope) {
        this.scope = scope;
    }

    ListServersRequest request(String viewer, int pageSize) {
        var request = ListServersRequest.newBuilder()
            .setViewerUuid(viewer).setOrderBy(sort.orderBy).setSearch(search)
            .setPage(PageRequest.newBuilder().setPageSize(pageSize).setPageToken(cursors.getLast()));
        if (scope == Scope.SPECTATE) {
            request.addKinds(ServerKind.SERVER_KIND_MINIGAME).addPhases(ServerPhase.SERVER_PHASE_READY);
        } else {
            request.addKinds(ServerKind.SERVER_KIND_PERSISTENT).addKinds(ServerKind.SERVER_KIND_CUSTOM_GAME);
        }
        request.setPublicOnly(scope != Scope.PERSONAL);
        request.setIncludeOfficial(scope == Scope.PUBLIC);
        if (!game.isEmpty()) request.addGameTypes(game);
        return request.build();
    }

    int pageNumber() { return cursors.size(); }
    Sort sort() { return sort; }
    String game() { return game; }
    String search() { return search; }

    void sortNext() {
        sort = sort.next();
        reset();
    }

    void game(String game) {
        this.game = game;
        reset();
    }

    void search(String search) {
        this.search = search.strip();
        reset();
    }

    void reset() {
        cursors.subList(1, cursors.size()).clear();
    }

    boolean next(String cursor) {
        if (cursor.isEmpty() || cursors.contains(cursor)) return false;
        cursors.add(cursor);
        return true;
    }

    boolean previous() {
        if (cursors.size() == 1) return false;
        cursors.removeLast();
        return true;
    }

    static <T> List<T> slice(List<T> values, int page, int size) {
        int start = (int) Math.min((long) Math.max(0, page) * size, values.size());
        return values.subList(start, Math.min(start + size, values.size()));
    }
}
