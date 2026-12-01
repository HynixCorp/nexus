package us.jcedeno.nexus.uhc.scenario.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MolesTest {
    @Test void picksOneMolePerRealTeamAndGroupsThemIntoFactionsOfTheTeamSize() {
        var moles = new Moles();
        List<Set<UUID>> teams = new ArrayList<>();
        for (int i = 0; i < 5; i++) teams.add(team(3));
        Set<UUID> solo = team(1);
        teams.add(solo);

        assertThat(moles.assigned()).isFalse();
        moles.assign(teams, 3, new Random(7));

        assertThat(moles.assigned()).isTrue();
        assertThat(moles.mole(solo.iterator().next())).isFalse();
        var factions = new ArrayList<String>();
        for (Set<UUID> team : teams.subList(0, 5)) {
            var hidden = team.stream().filter(moles::mole).toList();
            assertThat(hidden).hasSize(1);
            factions.add(moles.side(hidden.getFirst()));
        }
        var sizes = factions.stream().collect(Collectors.groupingBy(side -> side, Collectors.counting()));
        assertThat(sizes.values()).containsExactlyInAnyOrder(3L, 2L);
    }

    @Test void factionsProtectOnlyTheirOwnMembers() {
        var moles = new Moles();
        var red = team(2);
        var blue = team(2);
        moles.assign(List.of(red, blue), 2, new Random(1));
        UUID redMole = red.stream().filter(moles::mole).findFirst().orElseThrow();
        UUID blueMole = blue.stream().filter(moles::mole).findFirst().orElseThrow();
        UUID loyal = red.stream().filter(id -> !moles.mole(id)).findFirst().orElseThrow();

        assertThat(moles.allies(redMole, blueMole)).isTrue();
        assertThat(moles.allies(redMole, loyal)).isFalse();
        assertThat(moles.allies(loyal, redMole)).isFalse();
        assertThat(moles.side(loyal)).isNull();
        assertThat(moles.side(redMole)).isEqualTo(moles.side(blueMole));
    }

    @Test void checkpointKeepsFactionsAndClaimedKits() {
        var original = new Moles();
        var red = team(2);
        var blue = team(2);
        original.assign(List.of(red, blue), 1, new Random(3));
        var saved = new java.util.HashMap<>(original.snapshot());
        UUID claimed = red.stream().filter(original::mole).findFirst().orElseThrow();
        saved.put(claimed.toString(), "-" + saved.get(claimed.toString()));

        var restored = new Moles();
        restored.restore(saved);

        assertThat(restored.side(claimed)).isEqualTo(original.side(claimed));
        assertThat(restored.snapshot()).isEqualTo(saved);
        assertThat(restored.snapshot().get(claimed.toString())).startsWith("-");
    }

    private static Set<UUID> team(int size) {
        var members = new LinkedHashSet<UUID>();
        while (members.size() < size) members.add(UUID.randomUUID());
        return members;
    }
}
