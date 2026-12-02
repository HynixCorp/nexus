package us.jcedeno.nexus.proxy;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class InitialJoinsTest {
    @Test void countsOnlyTheFirstOutcomePerAuthenticatedSession() {
        var joins = new Metrics.InitialJoins<Object>();
        Object first = new Object();
        Object second = new Object();
        joins.start(first);
        joins.finish(first, true);
        joins.finish(first, true);
        joins.finish(first, false);
        joins.start(second);
        joins.finish(second, false);
        joins.finish(new Object(), false);
        assertThat(joins.succeeded.sum()).isEqualTo(1);
        assertThat(joins.failed.sum()).isEqualTo(1);
    }
}
