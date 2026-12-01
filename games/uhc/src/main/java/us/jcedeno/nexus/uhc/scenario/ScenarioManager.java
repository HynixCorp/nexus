package us.jcedeno.nexus.uhc.scenario;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.uhc.scenario.impl.BuiltinScenarios;

/** Owns scenario instances and their listener registrations for one match. */
public final class ScenarioManager implements AutoCloseable {
    private final ScenarioContext context;
    private final Map<String, Scenario> available = new LinkedHashMap<>();
    private final Map<String, List<Listener>> enabled = new LinkedHashMap<>();
    private final Set<String> selected = new LinkedHashSet<>();

    /** Creates a fresh registry from the built-in scenario catalog. */
    public ScenarioManager(ScenarioContext context) {
        this.context = context;
        for (Scenario scenario : BuiltinScenarios.all()) {
            if (available.putIfAbsent(scenario.id(), scenario) != null) {
                throw new IllegalStateException("Duplicate scenario ID " + scenario.id());
            }
        }
    }

    /** Scenarios in registry order, including disabled ones. */
    public Collection<Scenario> all() { return List.copyOf(available.values()); }

    /** Looks up a scenario by its case-insensitive ID. */
    public Optional<Scenario> find(String id) { return Optional.ofNullable(available.get(id.toLowerCase(Locale.ROOT))); }

    /** Whether a scenario is active. */
    public boolean enabled(String id) { return enabled.containsKey(id); }

    /** Number of scenarios currently enabled. */
    public int enabledCount() { return enabled.size(); }

    /** The enabled IDs in activation order, for the settings editor. */
    public String selection() { return String.join(",", selected); }

    /** Validates the full selection before applying a settings change. */
    public void select(String csv) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String entry : csv.split(",")) {
            String id = entry.trim().toLowerCase(Locale.ROOT);
            if (id.isEmpty()) continue;
            require(id);
            wanted.add(id);
        }
        Set<String> effective = new LinkedHashSet<>();
        for (String id : wanted) expand(id, effective);
        effective.forEach(id -> validate(id, effective));
        List<String> previous = List.copyOf(enabled.keySet());
        try {
            replace(effective);
            selected.clear();
            selected.addAll(wanted);
        } catch (RuntimeException failure) {
            replace(previous);
            throw failure;
        }
    }

    private void expand(String id, Set<String> effective) {
        if (effective.add(id)) require(id).includes().forEach(included -> expand(included, effective));
    }

    private void replace(Collection<String> wanted) {
        for (String id : List.copyOf(enabled.keySet()).reversed()) {
            if (!wanted.contains(id)) disable(id);
        }
        for (String id : wanted) {
            if (!enabled(id)) enable(id);
        }
    }

    /** Toggles one scenario, checking incompatibilities in both directions. */
    public boolean toggle(String id) {
        Scenario scenario = require(id);
        if (enabled(scenario.id()) && !selected.contains(scenario.id())) {
            throw new IllegalArgumentException(scenario.displayName() + " is included in an active scenario pack");
        }
        var wanted = new LinkedHashSet<>(selected);
        if (!wanted.remove(scenario.id())) wanted.add(scenario.id());
        select(String.join(",", wanted));
        return enabled(scenario.id());
    }

    private Scenario require(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("Unknown scenario " + id));
    }

    private void validate(String id, Collection<String> targets) {
        Scenario scenario = require(id);
        for (String other : targets) {
            if (!other.equals(id) && (scenario.incompatibleWith().contains(other)
                    || require(other).incompatibleWith().contains(id))) {
                throw new IllegalArgumentException(scenario.displayName() + " conflicts with " + require(other).displayName());
            }
        }
    }

    private void enable(String id) {
        Scenario scenario = require(id);
        var registered = new ArrayList<Listener>();
        try {
            scenario.enable(context);
            for (Listener listener : scenario.listeners()) {
                context.plugin().getServer().getPluginManager().registerEvents(listener, context.plugin());
                registered.add(listener);
            }
            enabled.put(id, List.copyOf(registered));
        } catch (RuntimeException failure) {
            registered.forEach(HandlerList::unregisterAll);
            stop(scenario);
            throw failure;
        }
    }

    private void disable(String id) {
        List<Listener> listeners = enabled.remove(id);
        if (listeners != null) {
            listeners.forEach(HandlerList::unregisterAll);
            stop(require(id));
        }
    }

    private void stop(Scenario scenario) {
        try {
            scenario.disable();
        } catch (RuntimeException failure) {
            context.plugin().getLogger().log(Level.WARNING, "Could not disable UHC scenario " + scenario.id(), failure);
        }
    }

    /** Captures state for enabled scenarios that need it after a restart. */
    public Map<String, Map<String, String>> snapshot() {
        var states = new LinkedHashMap<String, Map<String, String>>();
        enabled.keySet().forEach(id -> {
            Map<String, String> state = require(id).snapshot();
            if (!state.isEmpty()) states.put(id, Map.copyOf(state));
        });
        return states;
    }

    /** Restores state only for scenarios enabled by the saved selection. */
    public void restore(Map<String, Map<String, String>> states) {
        states.forEach((id, state) -> {
            if (enabled(id)) require(id).restore(state);
        });
    }

    @Override
    public void close() {
        replace(List.of());
        selected.clear();
    }
}
