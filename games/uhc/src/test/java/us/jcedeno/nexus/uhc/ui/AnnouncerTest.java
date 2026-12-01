package us.jcedeno.nexus.uhc.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.match.MatchClock;

class AnnouncerTest {
    private final Messages messages = mock(Messages.class);
    private final Player player = mock(Player.class);

    @Test void warnsOnlyAtConfiguredLeadTimesForEveryUpcomingMilestone() {
        var rules = SettingsFixtures.rules(Map.of("uhc.milestone-warning-seconds", "60, 10"));
        var clock = new MatchClock(rules);
        clock.advance(20L * 540);

        announce(rules, announcer -> {
            announcer.warn(clock.upcoming(), 539);
            verify(player, never()).sendMessage(any(Component.class));
            announcer.warn(clock.upcoming(), 540);
        });

        verify(messages).translate(eq(player), eq("uhc.milestone.final-heal"), any(TagResolver[].class));
        verify(messages).translate(eq(player), eq("uhc.announce.unit.minute"), any(TagResolver[].class));
        verify(player).sendMessage(any(Component.class));
        verify(player).playSound(any(Sound.class), eq(Sound.Emitter.self()));
    }

    @Test void disablingTitlesKeepsChatWarningsButSilencesTitlesAndSounds() {
        var rules = SettingsFixtures.rules(Map.of("uhc.announcement-titles", "false"));
        var clock = new MatchClock(rules);

        announce(rules, announcer -> {
            announcer.countdown(3);
            announcer.started(1200);
            announcer.reached(new MatchClock.Milestone(1200, MatchClock.Type.PVP, null));
            announcer.result(List.of("Winner"));
            announcer.warn(clock.upcoming(), 300);
        });

        verify(player, never()).showTitle(any(Title.class));
        verify(player, never()).playSound(any(Sound.class), any(Sound.Emitter.class));
        verify(player).sendMessage(any(Component.class));
    }

    @Test void titlesTheLastFiveCountdownSecondsAndTheResult() {
        var rules = SettingsFixtures.rules(Map.of());

        announce(rules, announcer -> {
            announcer.countdown(6);
            announcer.countdown(0);
            verify(player, never()).showTitle(any(Title.class));
            announcer.countdown(5);
            announcer.reached(new MatchClock.Milestone(4500, MatchClock.Type.TIME_LIMIT, null));
            announcer.result(List.of());
        });

        verify(player, times(2)).showTitle(any(Title.class));
        verify(messages).translate(eq(player), eq("uhc.announce.draw-title"), any(TagResolver[].class));
    }

    @Test void blankOrInvalidSoundKeysSilenceOnlyThatCue() {
        var config = SettingsFixtures.yaml();
        config.set("announcements.sounds.countdown.key", "");
        config.set("announcements.sounds.result.key", "Not A Key");
        when(messages.translate(any(), any(), any(TagResolver[].class))).thenReturn(Component.empty());
        var announcer = new Announcer(config, new UhcText(messages), () -> SettingsFixtures.rules(Map.of()),
                Logger.getLogger("AnnouncerTest"));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(player));
            announcer.countdown(2);
            announcer.result(List.of("Winner"));
            verify(player, never()).playSound(any(Sound.class), any(Sound.Emitter.class));
            announcer.reached(new MatchClock.Milestone(3000, MatchClock.Type.MEETUP, null));
            verify(player).playSound(any(Sound.class), eq(Sound.Emitter.self()));
        }
    }

    @Test void meetupSpeaksForTheFinalShrinkThatStartsWithIt() {
        var rules = SettingsFixtures.rules(Map.of("uhc.milestone-warning-seconds", "60"));
        var clock = new MatchClock(rules);
        clock.advance(20L * 2900);

        announce(rules, announcer -> {
            announcer.warn(clock.upcoming(), 2940);
            for (MatchClock.Milestone reached : clock.advance(20L * 3000)) announcer.reached(reached);
        });

        verify(messages).translate(eq(player), eq("uhc.milestone.meetup"), any(TagResolver[].class));
        verify(messages, never()).translate(eq(player), eq("uhc.milestone.border"), any(TagResolver[].class));
        verify(player).sendMessage(any(Component.class));
        verify(player).showTitle(any(Title.class));
    }

    @Test void summarizesLargeWinningTeams() {
        assertThat(Announcer.summary(List.of("A", "B", "C", "D"))).isEqualTo("A, B, C, D");
        assertThat(Announcer.summary(List.of("A", "B", "C", "D", "E", "F"))).isEqualTo("A, B, C +3");
    }

    private void announce(UhcSettings rules, java.util.function.Consumer<Announcer> action) {
        when(messages.translate(any(), any(), any(TagResolver[].class))).thenReturn(Component.empty());
        var config = new YamlConfiguration();
        config.setDefaults(SettingsFixtures.yaml());
        var announcer = new Announcer(config, new UhcText(messages), () -> rules, Logger.getLogger("AnnouncerTest"));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(player));
            action.accept(announcer);
        }
    }
}
