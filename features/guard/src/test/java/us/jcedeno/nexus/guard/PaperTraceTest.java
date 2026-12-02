package us.jcedeno.nexus.guard;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import io.papermc.paper.event.packet.ClientTickEndEvent;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PaperTraceTest {
    @RegisterExtension static final PaperExtension paper = new PaperExtension();
    final GuardPlugin guard = mock(GuardPlugin.class);
    final Player p = mock(Player.class);
    final UUID id = UUID.randomUUID();
    final Observations obs = new Observations(id);
    final EnumSet<Check> alerts = EnumSet.noneOf(Check.class);
    long now = 1000, impulseUntil;
    int ping;
    Location pos;
    PaperSignals signals;

    static GuardPolicy defaults() {
        var config = PaperTraceTest.class.getResourceAsStream("/config.yml");
        return new GuardPolicy(YamlConfiguration.loadConfiguration(new InputStreamReader(config, StandardCharsets.UTF_8)));
    }

    @BeforeEach void setup() {
        guard.policy = defaults();
        signals = new PaperSignals(guard, () -> now);
        pos = new Location(paper.server().addSimpleWorld("arena"), 0, 64, 0);
        when(p.getUniqueId()).thenReturn(id);
        when(p.getLocation()).thenAnswer(i -> pos.clone());
        when(p.getEyeLocation()).thenAnswer(i -> pos.clone().add(0, 1.62, 0));
        var inv = mock(PlayerInventory.class);
        when(p.getInventory()).thenReturn(inv);
        when(inv.getItemInMainHand()).thenReturn(ItemStack.of(Material.STICK));
        when(guard.observe(p)).thenReturn(obs);
        when(p.getPing()).thenAnswer(i -> ping);
        when(guard.motionExempt(p)).thenAnswer(i -> guard.tick < impulseUntil);
        doAnswer(i -> { impulseUntil = guard.tick + guard.policy.grace; return null; }).when(guard).impulse(p);
        doAnswer(i -> {
            Check c = i.getArgument(2);
            double value = i.<DoubleSupplier>getArgument(3).getAsDouble();
            var rule = guard.policy.rules.get(c);
            double vl = obs.levels[c.ordinal()].sample(value, rule.limit() * (1 + ping / 350.0),
                rule.buffer(), guard.policy.decay, now);
            if (vl >= guard.policy.alert) alerts.add(c);
            return null;
        }).when(guard).check(eq(p), eq(obs), any(), any());
    }

    void move(double x, double y, boolean ground) {
        now += 50;
        obs.lastPacket = ++guard.tick;
        pos.add(x, y, 0);
        when(p.isOnGround()).thenReturn(ground);
        signals.motionTick(p, obs);
    }

    @Test void modernAssistsAndKnockbackHaveGraceAfterLanding() {
        ping = 195;
        for (var effect : new PotionEffectType[]{PotionEffectType.LEVITATION, PotionEffectType.SLOW_FALLING}) {
            when(p.hasPotionEffect(effect)).thenReturn(true);
            for (int i=0;i<40;i++) move(2, .2, false);
            when(p.hasPotionEffect(effect)).thenReturn(false);
        }
        when(p.isGliding()).thenReturn(true);
        for (int i=0;i<40;i++) move(3, -.8, false);
        when(p.isGliding()).thenReturn(false);
        when(p.isRiptiding()).thenReturn(true);
        for (int i=0;i<40;i++) move(2, 1, false);
        when(p.isRiptiding()).thenReturn(false);
        when(p.getInventory().getItemInMainHand()).thenReturn(ItemStack.of(Material.MACE));
        for (int i=0;i<40;i++) move(2, -1, false);
        when(p.getInventory().getItemInMainHand()).thenReturn(ItemStack.of(Material.STICK));
        signals.velocity(new org.bukkit.event.player.PlayerVelocityEvent(p, new org.bukkit.util.Vector(3,2,0)));
        for (int i=0;i<40;i++) move(2, -.9, false);
        assertThat(alerts).isEmpty();
    }

    @Test void highLatencyGroundedJumpsAndOrdinaryCombat() {
        ping = 180;
        var target = mock(Player.class);
        doReturn(p.getInventory()).when(target).getInventory();
        when(target.getPing()).thenReturn(170);
        when(target.getBoundingBox()).thenAnswer(i -> new BoundingBox(pos.getX()-.3, pos.getY(), 3.6,
            pos.getX()+.3, pos.getY()+1.8, 4.2));
        for (int i=0;i<150;i++) {
            double dy = switch (i % 8) {
                case 0 -> .42;
                case 1 -> .33;
                case 2 -> .13;
                case 3 -> -.13;
                case 4 -> -.33;
                case 5 -> -.42;
                default -> 0;
            };
            move(.36,dy,i%8 >= 5);
            if (i%8 == 0) signals.attack(new PrePlayerAttackEntityEvent(p,target,true));
        }
        assertThat(alerts).isEmpty();
    }

    @Test void sustainedUnassistedMovement() {
        for (int i=0;i<55;i++) move(2, 2, true);
        for (int i=0;i<55;i++) move(.1, 0, false);
        for (int i=0;i<55;i++) move(.1, -.6, true);
        assertThat(alerts).containsExactlyInAnyOrder(Check.SPEED, Check.STEP, Check.HOVER, Check.NO_FALL);
    }

    @Test void distantRearHitsAtFixedCadenceAcrossMultipleTargets() {
        var targets = new Player[4];
        for (int i=0;i<targets.length;i++) {
            var t = targets[i] = mock(Player.class);
            doReturn(p.getInventory()).when(t).getInventory();
            when(t.getEntityId()).thenReturn(i+1);
            when(t.getBoundingBox()).thenAnswer(a -> new BoundingBox(-.3,64,-6.3,.3,66,-5.7));
        }
        for (int i=0;i<500;i++) {
            now += 20;
            guard.tick = i/4;
            signals.attack(new PrePlayerAttackEntityEvent(p, targets[i%4], true));
        }
        assertThat(alerts).containsExactlyInAnyOrder(Check.REACH, Check.AIM, Check.AUTOCLICK, Check.ATTACK_RATE, Check.MULTI_TARGET);
    }

    @Test void tickRateAndClientStalls() {
        var event = new ClientTickEndEvent(p);
        ping = 180;
        for (int i=0;i<140;i++) { now += 50; signals.clientTick(event); }
        now += 750;
        signals.clientTick(event);
        verify(guard).exempt(id, guard.policy.recovery);
        assertThat(alerts).isEmpty();
        obs.lastPacketMillis = -1;
        ping = 0;
        for (int i=0;i<600;i++) { now += 20; signals.clientTick(event); }
        assertThat(alerts).containsExactly(Check.TIMER);
    }

    @Test void worldAndContainerSignals() {
        Block block = mock(Block.class);
        when(block.getLocation()).thenAnswer(i -> pos.clone().subtract(.5,1,.5));
        when(block.getY()).thenReturn(63);
        when(block.getBreakSpeed(p)).thenReturn(.03f);
        var dig = mock(BlockDamageEvent.class);
        when(dig.getPlayer()).thenReturn(p);
        when(dig.getBlock()).thenReturn(block);
        var place = mock(BlockPlaceEvent.class);
        when(place.getPlayer()).thenReturn(p);
        when(place.getBlock()).thenReturn(block);
        var click = mock(InventoryClickEvent.class);
        var view = mock(InventoryView.class);
        when(view.getType()).thenReturn(InventoryType.CHEST);
        when(click.getView()).thenReturn(view);
        when(click.getWhoClicked()).thenReturn(p);
        doReturn(p.getInventory()).when(click).getClickedInventory();
        var input = mock(Input.class);
        when(p.getCurrentInput()).thenReturn(input);
        when(input.isForward()).thenReturn(true);
        // Normal tool finishes, below-foot placements while looking down, and a stationary chest user.
        pos.setPitch(80);
        for (int i=0;i<50;i++) {
            signals.dig(dig);
            now += 1650;
            guard.tick += 33;
            obs.movement = 0;
            signals.broken(new BlockBreakEvent(block, p));
            signals.place(place);
            signals.click(click);
        }
        assertThat(alerts).isEmpty();
        pos.setPitch(0);
        for (int i=0;i<400;i++) {
            now += 25;
            guard.tick = i/5;
            obs.movement = .35;
            when(block.getBlockKey()).thenReturn((long)i);
            signals.dig(dig);
            signals.broken(new BlockBreakEvent(block, p));
            signals.place(place);
            signals.click(click);
        }
        assertThat(alerts).containsExactlyInAnyOrder(Check.FAST_BREAK, Check.NUKER, Check.FAST_PLACE, Check.SCAFFOLD, Check.INVENTORY);
    }
}
