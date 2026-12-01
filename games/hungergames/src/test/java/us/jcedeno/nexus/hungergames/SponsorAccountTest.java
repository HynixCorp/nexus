package us.jcedeno.nexus.hungergames;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SponsorAccountTest {
    @Test void paysOnlyForCompletedIntervalsAndCapsCredit() {
        var ledger = new SponsorAccount();
        ledger.watch(2, 3, 5);
        assertThat(ledger.balance()).isZero();
        ledger.watch(2, 3, 5);
        assertThat(ledger.balance()).isEqualTo(3);
        ledger.watch(2, 3, 5);
        ledger.watch(2, 3, 5);
        assertThat(ledger.balance()).isEqualTo(5);
    }

    @Test void verifiesCostAndCooldownBeforeDebiting() {
        var ledger = new SponsorAccount();
        ledger.watch(1, 5, 5);
        assertThat(ledger.buy(6, 0, 4)).isFalse();
        assertThat(ledger.buy(2, 0, 4)).isTrue();
        assertThat(ledger.buy(2, 0, 4)).isFalse();
        assertThat(ledger.buy(2, 3, 4)).isFalse();
        assertThat(ledger.balance()).isEqualTo(3);
        assertThat(ledger.buy(3, 4, 4)).isTrue();
        assertThat(ledger.balance()).isZero();
    }
}
