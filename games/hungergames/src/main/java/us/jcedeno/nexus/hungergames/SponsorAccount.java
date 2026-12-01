package us.jcedeno.nexus.hungergames;

/** Main-thread ledger. Online time earns credit. Cooldowns use the match clock across reconnects. */
final class SponsorAccount {
    private int watched;
    private int balance;
    private int availableAt;

    void watch(int interval, int reward, int cap) {
        if (++watched >= interval) {
            watched = 0;
            balance = Math.min(cap, balance + reward);
        }
    }

    int balance() { return balance; }

    boolean buy(int price, int now, int cooldown) {
        if (balance < price || now < availableAt) return false;
        balance -= price;
        availableAt = now + cooldown;
        return true;
    }
}
