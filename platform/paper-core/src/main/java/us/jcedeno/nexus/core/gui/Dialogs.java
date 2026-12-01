package us.jcedeno.nexus.core.gui;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput.OptionEntry;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.text.Messages;

/** Paper-native prompts with player-bound, single-use callbacks and a deadline. */
public final class Dialogs implements Listener, AutoCloseable {
    private static final String INPUT = "value";
    private final Plugin plugin;
    private final Messages messages;
    private final long timeoutTicks;
    private final ClickCallback.Options callbackOptions;
    private final Map<UUID, Pending<?>> pending = new HashMap<>();
    private boolean closed;

    /** Registers dialog cleanup and sets the lifetime of each prompt. */
    public Dialogs(Plugin plugin, Messages messages, int timeoutSeconds) {
        if (timeoutSeconds < 1) throw new IllegalArgumentException("Dialog timeout must be positive");
        this.plugin = plugin;
        this.messages = messages;
        timeoutTicks = timeoutSeconds * 20L;
        callbackOptions = ClickCallback.Options.builder().uses(1).lifetime(Duration.ofSeconds(timeoutSeconds)).build();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Prompts for text and returns empty on cancellation or invalid submission. */
    public CompletableFuture<Optional<String>> text(
        Player player, Component title, Component label, String initial, int maxLength
    ) {
        if (maxLength < 1 || initial.length() > maxLength) throw new IllegalArgumentException("Invalid text length");
        return show(player, title, null, () -> List.of(DialogInput.text(INPUT, label).initial(initial).maxLength(maxLength).build()),
            response -> Optional.ofNullable(response.getText(INPUT)).filter(value -> value.length() <= maxLength));
    }

    /** Prompts with a numeric slider. An absent step lets Minecraft choose its default precision. */
    public CompletableFuture<Optional<Float>> number(
        Player player, Component title, Component label, float min, float max, float initial, Float step
    ) {
        if (!Float.isFinite(min) || !Float.isFinite(max) || min >= max
            || !Float.isFinite(initial) || initial < min || initial > max
            || (step != null && (!Float.isFinite(step) || step <= 0))) {
            throw new IllegalArgumentException("Invalid slider bounds, initial value, or step");
        }
        return show(player, title, null,
            () -> List.of(DialogInput.numberRange(INPUT, label, min, max).initial(initial).step(step).build()),
            response -> Optional.ofNullable(response.getFloat(INPUT)).filter(value -> Float.isFinite(value) && value >= min && value <= max));
    }

    /** Returns the selected choice key. The first choice is used if initial is null. */
    public CompletableFuture<Optional<String>> singleChoice(
        Player player, Component title, Component label, List<Choice> choices, String initial
    ) {
        List<Choice> entries = validate(choices);
        String selected = initial == null ? entries.getFirst().key() : initial;
        Set<String> keys = new HashSet<>(entries.stream().map(Choice::key).toList());
        if (!keys.contains(selected)) throw new IllegalArgumentException("Unknown initial choice");
        return show(player, title, null, () -> List.of(DialogInput.singleOption(INPUT, label,
            entries.stream().map(choice -> OptionEntry.create(choice.key(), choice.label(), choice.key().equals(selected))).toList()).build()),
            response -> Optional.ofNullable(response.getText(INPUT)).filter(keys::contains));
    }

    /** Builds one native checkbox per choice and returns the checked keys, including an empty selection. */
    public CompletableFuture<Optional<Set<String>>> multiChoice(
        Player player, Component title, List<Choice> choices, Set<String> selected
    ) {
        List<Choice> entries = validate(choices);
        Set<String> initial = Set.copyOf(selected);
        if (!entries.stream().map(Choice::key).toList().containsAll(initial)) throw new IllegalArgumentException("Unknown initial choice");
        return show(player, title, null, () -> {
            List<DialogInput> inputs = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                Choice entry = entries.get(i);
                inputs.add(DialogInput.bool("choice_" + i, entry.label()).initial(initial.contains(entry.key())).build());
            }
            return inputs;
        }, response -> {
            Set<String> checked = new LinkedHashSet<>();
            for (int i = 0; i < entries.size(); i++) {
                Boolean value = response.getBoolean("choice_" + i);
                if (value == null) return Optional.empty();
                if (value) checked.add(entries.get(i).key());
            }
            return Optional.of(Set.copyOf(checked));
        });
    }

    /** Returns true only after the player selects Confirm. */
    public CompletableFuture<Boolean> confirm(Player player, Component title, Component body) {
        return show(player, title, body, List::of, ignored -> Optional.of(true)).thenApply(value -> value.orElse(false));
    }

    /** Cancels the active Nexus dialog for this player, if any. */
    public void cancel(Player player) {
        Schedulers.sync(plugin, () -> {
            Pending<?> active = pending.get(player.getUniqueId());
            if (active != null) active.cancel(true);
        });
    }

    @EventHandler
    private void onQuit(PlayerQuitEvent event) {
        Pending<?> active = pending.get(event.getPlayer().getUniqueId());
        if (active != null) active.cancel(false);
    }

    @Override
    public void close() {
        if (Bukkit.isPrimaryThread()) closeOnMain();
        else Schedulers.sync(plugin, this::closeOnMain);
    }

    private void closeOnMain() {
        closed = true;
        HandlerList.unregisterAll(this);
        List.copyOf(pending.values()).forEach(active -> active.cancel(true));
    }

    private <T> CompletableFuture<Optional<T>> show(
        Player player, Component title, Component body, java.util.function.Supplier<List<DialogInput>> inputs,
        Function<DialogResponseView, Optional<T>> parse
    ) {
        var active = new Pending<T>(player);
        active.result.whenComplete((ignored, failure) -> {
            if (active.result.isCancelled()) Schedulers.sync(plugin, () -> active.cancel(true));
        });
        Schedulers.sync(plugin, () -> {
            if (active.result.isDone()) return;
            if (closed || !player.isOnline()) {
                active.result.complete(Optional.empty());
                return;
            }
            var base = DialogBase.builder(title).inputs(inputs.get()).canCloseWithEscape(false).pause(false)
                .afterAction(DialogBase.DialogAfterAction.CLOSE);
            if (body != null) base.body(List.of(DialogBody.plainMessage(body)));
            ActionButton submit = button(player, "nexus.menu.confirm", (response, audience) -> {
                if (response != null && audience.equals(player)) {
                    Schedulers.sync(plugin, () -> active.submit(response, parse));
                }
            });
            ActionButton cancel = button(player, "nexus.menu.cancel", (ignored, audience) -> {
                if (audience.equals(player)) Schedulers.sync(plugin, () -> active.cancel(false));
            });
            Dialog dialog = Dialog.create(factory -> factory.empty().base(base.build()).type(DialogType.confirmation(submit, cancel)));
            Pending<?> old = pending.put(player.getUniqueId(), active);
            if (old != null) old.cancel(false);
            if (pending.get(player.getUniqueId()) != active) return;
            active.timeout = plugin.getServer().getScheduler().runTaskLater(plugin, () -> active.cancel(true), timeoutTicks);
            player.showDialog(dialog);
        }).whenComplete((ignored, failure) -> {
            if (failure == null) return;
            active.result.completeExceptionally(failure);
            Schedulers.sync(plugin, () -> active.cancel(false));
        });
        return active.result;
    }

    private ActionButton button(Player player, String key, DialogActionCallback action) {
        return ActionButton.builder(messages.translate(player, key))
            .action(DialogAction.customClick(action, callbackOptions)).build();
    }

    private static List<Choice> validate(List<Choice> choices) {
        List<Choice> entries = List.copyOf(choices);
        if (entries.isEmpty() || entries.stream().map(Choice::key).distinct().count() != entries.size()) {
            throw new IllegalArgumentException("At least one choice and unique keys are required");
        }
        return entries;
    }

    /** A stable submitted key and its localized display label. */
    public record Choice(String key, Component label) {
        /** Rejects keys that cannot be represented as a native option ID. */
        public Choice {
            if (key.isBlank()) throw new IllegalArgumentException("Choice key is blank");
            java.util.Objects.requireNonNull(label);
        }
    }

    private final class Pending<T> {
        private final Player player;
        private final CompletableFuture<Optional<T>> result = new CompletableFuture<>();
        private BukkitTask timeout;

        private Pending(Player player) {
            this.player = player;
        }

        private void submit(DialogResponseView response, Function<DialogResponseView, Optional<T>> parse) {
            if (!detach()) return;
            try {
                result.complete(parse.apply(response));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        }

        private void cancel(boolean closeDialog) {
            boolean wasActive = detach();
            try {
                if (wasActive && closeDialog && player.isOnline()) player.closeDialog();
            } finally {
                result.complete(Optional.empty());
            }
        }

        private boolean detach() {
            if (timeout != null) timeout.cancel();
            return pending.remove(player.getUniqueId(), this);
        }
    }
}
