package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.lobby.DirectoryQuery.Scope.PUBLIC;

import java.util.List;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.testing.FakeControlPlaneClient;
import us.jcedeno.nexus.proto.v1.Server;

class DirectoryQueryTest {
    @Test
    void drivesPublicSortingFilteringSearchAndPaginationThroughTheClientContract() {
        try (var rpc = new FakeControlPlaneClient()) {
            var query = new DirectoryQuery(PUBLIC);
            var first = rpc.listServers(query.request("viewer", 1)).join();
            assertThat(first.getServersList()).extracting(Server::getId).containsExactly("uhc-dev");
            assertThat(query.next(first.getNextPageToken())).isTrue();
            assertThat(query.pageNumber()).isEqualTo(2);
            assertThat(rpc.listServers(query.request("viewer", 1)).join().getServersList())
                .extracting(Server::getId).containsExactly("oakwood");
            assertThat(query.next(first.getNextPageToken())).isFalse();
            assertThat(query.previous()).isTrue();
            assertThat(query.previous()).isFalse();

            query.sortNext();
            assertThat(query.request("viewer", 1).getOrderBy()).isEqualTo("created_desc");
            query.sortNext();
            assertThat(rpc.listServers(query.request("viewer", 10)).join().getServersList())
                .extracting(Server::getId).containsExactly("mossy-hollow", "oakwood", "uhc-dev");
            query.game("survival");
            query.search("  Oakwood  ");
            assertThat(rpc.listServers(query.request("viewer", 10)).join().getServersList())
                .extracting(Server::getId).containsExactly("oakwood");
            assertThat(query.request("viewer", 10).getPage().getPageToken()).isEmpty();
            assertThat(query.request("viewer", 10).getPublicOnly()).isTrue();
        }
    }

    @Test
    void resetsOpaqueCursorWhenAnyFilterOrSortChanges() {
        var query = new DirectoryQuery(PUBLIC);
        assertThat(query.next("opaque_1")).isTrue();
        assertThat(query.next("opaque_2")).isTrue();
        query.search("a");
        assertThat(query.pageNumber()).isEqualTo(1);
        query.next("opaque_3");
        query.game("uhc");
        assertThat(query.pageNumber()).isEqualTo(1);
        query.next("opaque_4");
        query.sortNext();
        assertThat(query.pageNumber()).isEqualTo(1);
    }

    @Test
    void slicesLocalListsIncludingPartialAndOutOfRangePages() {
        List<String> items = List.of("one", "two", "three");
        assertThat(DirectoryQuery.slice(items, 0, 2)).containsExactly("one", "two");
        assertThat(DirectoryQuery.slice(items, 1, 2)).containsExactly("three");
        assertThat(DirectoryQuery.slice(items, Integer.MAX_VALUE, 2)).isEmpty();
    }
}
