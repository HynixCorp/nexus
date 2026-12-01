package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.skywars.EventTimeline.Event;
import us.jcedeno.nexus.skywars.EventTimeline.Scheduled;

class EventTimelineTest {
    @Test
    void eventFiresOnDeadlineAndDisplayRoundsUp() {
        var timeline = new EventTimeline(30, 60, 90, 120);
        assertThat(timeline.next().orElseThrow().secondsRemaining(599)).isEqualTo(1);
        assertThat(timeline.advance(599)).isEmpty();
        assertThat(timeline.advance(600)).containsExactly(new Scheduled(Event.FIRST_REFILL, 600));
        assertThat(timeline.advance(600)).isEmpty();
        assertThat(timeline.next()).contains(new Scheduled(Event.SECOND_REFILL, 1200));
    }

    @Test
    void catchesUpInOrderAndRejectsEqualOrOutOfOrderDeadlines() {
        var timeline = new EventTimeline(30, 60, 90, 120);
        assertThat(timeline.advance(2400)).extracting(Scheduled::event)
            .containsExactly(Event.FIRST_REFILL, Event.SECOND_REFILL, Event.SUDDEN_DEATH, Event.TIME_LIMIT);
        assertThat(timeline.next()).isEmpty();
        assertThat(timeline.advance(2500)).isEmpty();
        assertThatThrownBy(() -> new EventTimeline(30, 30, 90, 120)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventTimeline(30, 90, 60, 120)).isInstanceOf(IllegalArgumentException.class);
    }
}
