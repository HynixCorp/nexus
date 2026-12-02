package us.jcedeno.nexus.client.roles;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The network role catalog: every role a player profile can hold, its display name and prefix, its staff rank,
 * the roles it may grant, and the in-game permission nodes it grants with inheritance resolved.
 *
 * <p>The canonical catalog is the {@value #RESOURCE} resource of this library, shared by Velocity and Paper. The
 * control plane enforces the same role IDs, ranks and grant rules, and tests in {@code services/} and {@code web/}
 * read the same file. A server can change display names and prefixes and add or remove permission nodes with an
 * override file named {@value #OVERRIDE_FILE} in its plugin data folder. Ranks, grants and inheritance are fixed,
 * because the control plane enforces them. A removed node ({@code "-node"}) also leaves the roles that inherit it.
 */
public final class RoleCatalog {
    /** Classpath location of the canonical catalog. */
    public static final String RESOURCE = "nexus/roles.json";
    /** File name of the optional server override in a plugin data folder. */
    public static final String OVERRIDE_FILE = "roles.json";
    private static final int SCHEMA = 1;
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final Pattern NODE = Pattern.compile("[A-Za-z0-9_.*-]{1,128}");
    private static final Gson GSON = new Gson();

    private final List<RoleDefinition> roles;
    private final Map<String, RoleDefinition> byId;

    private RoleCatalog(List<RoleDefinition> roles) {
        this.roles = List.copyOf(roles);
        Map<String, RoleDefinition> index = new LinkedHashMap<>();
        roles.forEach(role -> index.put(role.id(), role));
        byId = Collections.unmodifiableMap(index);
    }

    /** The canonical catalog without any server override. */
    public static RoleCatalog defaults() {
        try (Reader canonical = canonicalReader()) {
            return parse(canonical, null, warning -> { });
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * The canonical catalog with the override at {@code overrideFile} applied when that file exists.
     *
     * @param warnings receives one message per ignored override entry
     * @throws IOException when the override cannot be read
     * @throws IllegalArgumentException when the override is malformed
     */
    public static RoleCatalog load(Path overrideFile, Consumer<String> warnings) throws IOException {
        try (Reader canonical = canonicalReader()) {
            if (overrideFile == null || !Files.isRegularFile(overrideFile)) return parse(canonical, null, warnings);
            try (Reader override = Files.newBufferedReader(overrideFile, StandardCharsets.UTF_8)) {
                return parse(canonical, override, warnings);
            }
        }
    }

    /**
     * Parses a canonical catalog and an optional override. The canonical document is strict JSON. The override may
     * contain comments.
     *
     * @throws IllegalArgumentException when either document is malformed or the canonical catalog is inconsistent
     */
    public static RoleCatalog parse(Reader canonical, Reader override, Consumer<String> warnings) {
        var base = read(canonical, Strictness.LEGACY_STRICT, "role catalog");
        if (base.schema() == null || base.schema() != SCHEMA) throw invalid("role catalog schema must be " + SCHEMA);
        Map<String, Draft> drafts = drafts(base.roles());
        if (override != null) applyOverride(drafts, read(override, Strictness.LENIENT, "role override"), warnings);
        return new RoleCatalog(resolve(drafts));
    }

    /** Every role in display order: staff from the highest rank down, then the roles without a rank. */
    public List<RoleDefinition> roles() {
        return roles;
    }

    /** The role named {@code id}. */
    public Optional<RoleDefinition> role(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /** The union of the permission bundles of the held roles, sorted. Unknown roles grant nothing. */
    public SortedSet<String> permissions(Collection<String> held) {
        TreeSet<String> nodes = new TreeSet<>();
        for (String id : held) {
            var role = byId.get(id);
            if (role != null) nodes.addAll(role.permissions());
        }
        return Collections.unmodifiableSortedSet(nodes);
    }

    /** The held role with the highest display priority that has a prefix. */
    public Optional<RoleDefinition> display(Collection<String> held) {
        return roles.stream().filter(role -> held.contains(role.id()) && !role.prefix().isBlank()).findFirst();
    }

    /** The highest staff rank among the held roles, {@code 0} without a staff role. */
    public int rank(Collection<String> held) {
        return held.stream().map(byId::get).filter(java.util.Objects::nonNull).mapToInt(RoleDefinition::rank).max().orElse(0);
    }

    /** The known roles among {@code held}, without duplicates, in display order. */
    public List<String> order(Collection<String> held) {
        return roles.stream().map(RoleDefinition::id).filter(held::contains).toList();
    }

    private static Reader canonicalReader() {
        InputStream stream = RoleCatalog.class.getClassLoader().getResourceAsStream(RESOURCE);
        if (stream == null) throw new IllegalStateException("missing " + RESOURCE + " resource");
        return new InputStreamReader(stream, StandardCharsets.UTF_8);
    }

    private static FileDto read(Reader source, Strictness strictness, String what) {
        try {
            JsonReader reader = new JsonReader(source);
            reader.setStrictness(strictness);
            FileDto file = GSON.fromJson(reader, FileDto.class);
            if (file == null) throw invalid(what + " is empty");
            return file;
        } catch (JsonParseException failure) {
            throw new IllegalArgumentException("malformed " + what + ": " + failure.getMessage(), failure);
        }
    }

    private static Map<String, Draft> drafts(List<RoleDto> entries) {
        if (entries == null || entries.isEmpty()) throw invalid("role catalog lists no roles");
        Map<String, Draft> drafts = new LinkedHashMap<>();
        for (RoleDto entry : entries) {
            if (entry == null || entry.id() == null || !ID.matcher(entry.id()).matches()) {
                throw invalid("role IDs must match " + ID.pattern());
            }
            if (entry.name() == null || entry.name().isBlank()) throw invalid(entry.id() + " needs a name");
            int rank = entry.rank() == null ? 0 : entry.rank();
            if (rank < 0) throw invalid(entry.id() + " has a negative rank");
            var draft = new Draft(entry.id(), entry.name(), rank, entry.prefix(), list(entry.inherits()), list(entry.grants()));
            for (String node : list(entry.permissions())) draft.added.add(node(entry.id(), node, false));
            if (drafts.putIfAbsent(entry.id(), draft) != null) throw invalid("duplicate role " + entry.id());
        }
        for (Draft draft : drafts.values()) {
            for (String parent : draft.inherits) {
                if (!drafts.containsKey(parent)) throw invalid(draft.id + " inherits unknown role " + parent);
            }
            for (String granted : draft.grants) {
                Draft target = drafts.get(granted);
                if (target == null) throw invalid(draft.id + " grants unknown role " + granted);
                if (target.rank >= draft.rank) throw invalid(draft.id + " cannot grant " + granted + " at an equal or higher rank");
            }
        }
        return drafts;
    }

    private static void applyOverride(Map<String, Draft> drafts, FileDto override, Consumer<String> warnings) {
        if (override.schema() != null && override.schema() != SCHEMA) throw invalid("role override schema must be " + SCHEMA);
        if (override.roles() == null) return;
        for (RoleDto entry : override.roles()) {
            if (entry == null || entry.id() == null) throw invalid("every role override needs an id");
            Draft draft = drafts.get(entry.id());
            if (draft == null) {
                warnings.accept("Ignoring override for unknown role '" + entry.id() + "'; only catalog roles can be assigned");
                continue;
            }
            if (entry.rank() != null || entry.grants() != null || entry.inherits() != null) {
                warnings.accept("Ignoring rank, grants and inherits in the override for '" + entry.id()
                    + "'; the control plane enforces the canonical values");
            }
            if (entry.name() != null && !entry.name().isBlank()) draft.name = entry.name();
            if (entry.prefix() != null) draft.prefix = entry.prefix();
            for (String raw : list(entry.permissions())) {
                String node = node(entry.id(), raw, true);
                if (node.startsWith("-")) {
                    draft.added.remove(node.substring(1));
                    draft.removed.add(node.substring(1));
                } else {
                    draft.removed.remove(node);
                    draft.added.add(node);
                }
            }
        }
    }

    private static List<RoleDefinition> resolve(Map<String, Draft> drafts) {
        Map<String, Set<String>> effective = new HashMap<>();
        List<RoleDefinition> resolved = new ArrayList<>();
        for (Draft draft : drafts.values()) {
            var permissions = effective(draft, drafts, effective, new HashSet<>());
            resolved.add(new RoleDefinition(draft.id, draft.name, draft.rank, draft.prefix, draft.inherits, draft.grants, permissions));
        }
        return resolved;
    }

    private static Set<String> effective(Draft draft, Map<String, Draft> drafts, Map<String, Set<String>> memo, Set<String> path) {
        Set<String> known = memo.get(draft.id);
        if (known != null) return known;
        if (!path.add(draft.id)) throw invalid("role inheritance cycle through " + draft.id);
        TreeSet<String> nodes = new TreeSet<>();
        for (String parent : draft.inherits) nodes.addAll(effective(drafts.get(parent), drafts, memo, path));
        nodes.addAll(draft.added);
        nodes.removeAll(draft.removed);
        path.remove(draft.id);
        Set<String> result = Collections.unmodifiableSet(nodes);
        memo.put(draft.id, result);
        return result;
    }

    private static String node(String role, String raw, boolean negatable) {
        String node = raw == null ? "" : raw.strip();
        String bare = negatable && node.startsWith("-") ? node.substring(1) : node;
        if (!NODE.matcher(bare).matches()) throw invalid(role + " lists an invalid permission node '" + raw + "'");
        return node;
    }

    private static List<String> list(List<String> values) {
        return values == null ? List.of() : values;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private record FileDto(Integer schema, List<RoleDto> roles) { }

    private record RoleDto(String id, String name, Integer rank, String prefix, List<String> inherits,
                           List<String> grants, List<String> permissions) { }

    private static final class Draft {
        private final String id;
        private final int rank;
        private final List<String> inherits;
        private final List<String> grants;
        private final Set<String> added = new TreeSet<>();
        private final Set<String> removed = new TreeSet<>();
        private String name;
        private String prefix;

        private Draft(String id, String name, int rank, String prefix, List<String> inherits, List<String> grants) {
            this.id = id;
            this.name = name;
            this.rank = rank;
            this.prefix = prefix == null ? "" : prefix;
            this.inherits = List.copyOf(inherits);
            this.grants = List.copyOf(grants);
        }
    }
}
