package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.sandbox.DockerHostSpec;
import org.kendar.llm.harness.settings.SettingsSink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The docker hosts an admin allows for the sandbox containers, in the host section {@value #SECTION} of the stored
 * settings: {@code {"main": "<name>", "placement": "main|least-loaded", "hosts": [{"name", "host", "trustStore",
 * "trustStorePassword", "allowInsecure", "lost"}]}}. {@code main} names the entry every user without an override gets;
 * absent, the DOCKER_HOST of the process. {@code placement: least-loaded} spreads the users without an override over
 * every entry instead: an owner goes to the host with the fewest containers when its first container is made, and
 * stays there ({@code main} is then not used). A user's
 * override ({@code dockerHost} in their settings, admin only) can only name an entry of the list, never a free URL.
 * {@code trustStorePassword} is an {@code env:NAME} reference, never the secret.
 */
public final class DockerHostSettings {

    public static final String SECTION = SettingsSink.HOST_PREFIX + "dockerHosts";
    /** Key of the per-user override in the user's settings. */
    public static final String USER_KEY = "dockerHost";
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern ENDPOINT = Pattern.compile("(tcp|ssh|unix|npipe)://[^\\s]{1,500}");
    private static final int MAX_HOSTS = 50;

    /**
     * One allowlist entry as stored; the password is still its reference. {@code lost}: the host is gone (marked by
     * {@link #markLost}): nobody is placed on it, an override naming it is ignored, and whenever it answers again the
     * sweep removes the sandbox containers and volumes left on it (their owners were moved to other hosts).
     */
    public record Entry(String name, String host, String trustStore, String trustStorePassword, boolean allowInsecure,
                        boolean lost) {
    }

    /** Placement of the users without an override: the main host. */
    public static final String MAIN = "main";
    /** Placement of the users without an override: the least loaded host of the list. */
    public static final String LEAST_LOADED = "least-loaded";

    /** The parsed section; {@code placement} is {@value #MAIN} or {@value #LEAST_LOADED}. */
    public record Config(String main, String placement, List<Entry> hosts) {
        public static final Config NONE = new Config(null, MAIN, List.of());

        public boolean leastLoaded() {
            return LEAST_LOADED.equals(placement);
        }

        Optional<Entry> find(String name) {
            return hosts.stream().filter(e -> e.name().equals(name)).findFirst();
        }

        public ObjectNode toJson() {
            ObjectNode n = JsonNodeFactory.instance.objectNode();
            if (main != null) n.put("main", main);
            if (leastLoaded()) n.put("placement", placement);
            ArrayNode a = n.putArray("hosts");
            for (Entry e : hosts) {
                ObjectNode h = a.addObject();
                h.put("name", e.name());
                h.put("host", e.host());
                if (e.trustStore() != null) h.put("trustStore", e.trustStore());
                if (e.trustStorePassword() != null) h.put("trustStorePassword", e.trustStorePassword());
                if (e.allowInsecure()) h.put("allowInsecure", true);
                if (e.lost()) h.put("lost", true);
            }
            return n;
        }

        /** The same list with the entry {@code name} marked lost or not. */
        Config withLost(String name, boolean lost) {
            List<Entry> out = new ArrayList<>();
            for (Entry e : hosts) {
                out.add(e.name().equals(name) ? new Entry(e.name(), e.host(), e.trustStore(), e.trustStorePassword(),
                        e.allowInsecure(), lost) : e);
            }
            return new Config(main, placement, List.copyOf(out));
        }
    }

    private final SettingsSink sink;
    private final Function<String, String> env;

    /** @param sink the stored settings; null: the list is empty and not editable */
    public DockerHostSettings(SettingsSink sink) {
        this(sink, System::getenv);
    }

    public DockerHostSettings(SettingsSink sink, Function<String, String> env) {
        this.sink = sink;
        this.env = env;
    }

    public boolean editable() {
        return sink != null;
    }

    /** The list in force; a stored value that cannot be read counts as empty (and is logged by the caller's store). */
    public Config current() {
        Optional<JsonNode> stored = sink == null ? Optional.empty() : sink.get(SECTION);
        if (stored.isEmpty()) return Config.NONE;
        try {
            return parse(stored.get());
        } catch (IllegalArgumentException e) {
            return Config.NONE;
        }
    }

    /**
     * Strict read.
     *
     * @throws IllegalArgumentException for an invalid name, endpoint or reference, a duplicate name, or a main that is
     *                                  not in the list
     */
    public static Config parse(JsonNode n) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("docker hosts must be an object {main, hosts}");
        n.fieldNames().forEachRemaining(k -> {
            if (!k.equals("main") && !k.equals("hosts") && !k.equals("placement")) throw new IllegalArgumentException("docker hosts has no field '" + k + "'");
        });
        JsonNode hs = n.path("hosts");
        if (!hs.isMissingNode() && !hs.isArray()) throw new IllegalArgumentException("'hosts' must be an array");
        if (hs.size() > MAX_HOSTS) throw new IllegalArgumentException("At most " + MAX_HOSTS + " docker hosts");
        Map<String, Entry> out = new LinkedHashMap<>();
        for (JsonNode h : hs) {
            if (!h.isObject()) throw new IllegalArgumentException("each docker host must be an object");
            h.fieldNames().forEachRemaining(k -> {
                if (!List.of("name", "host", "trustStore", "trustStorePassword", "allowInsecure", "lost").contains(k)) {
                    throw new IllegalArgumentException("a docker host has no field '" + k + "'");
                }
            });
            String name = text(h, "name");
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Docker host name: 1-64 of a-z, 0-9, '_' and '-'");
            }
            String host = text(h, "host");
            if (host == null || !ENDPOINT.matcher(host).matches()) {
                throw new IllegalArgumentException("Docker host '" + name + "': the endpoint must be tcp://, ssh://, unix:// or npipe://...");
            }
            String pw = text(h, "trustStorePassword");
            if (pw != null && !pw.matches("env:[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("Docker host '" + name + "': trustStorePassword must be an env:NAME reference");
            }
            JsonNode ins = h.path("allowInsecure");
            if (!ins.isMissingNode() && !ins.isNull() && !ins.isBoolean()) {
                throw new IllegalArgumentException("Docker host '" + name + "': allowInsecure must be true or false");
            }
            JsonNode lost = h.path("lost");
            if (!lost.isMissingNode() && !lost.isNull() && !lost.isBoolean()) {
                throw new IllegalArgumentException("Docker host '" + name + "': lost must be true or false");
            }
            if (out.put(name, new Entry(name, host, text(h, "trustStore"), pw, ins.asBoolean(false),
                    lost.asBoolean(false))) != null) {
                throw new IllegalArgumentException("Docker host '" + name + "' is listed twice");
            }
        }
        String main = text(n, "main");
        if (main != null && !out.containsKey(main)) {
            throw new IllegalArgumentException("The main docker host '" + main + "' is not in the list");
        }
        if (main != null && out.get(main).lost()) {
            throw new IllegalArgumentException("The main docker host '" + main + "' is lost: choose another main host");
        }
        String placement = text(n, "placement");
        if (placement == null) placement = MAIN;
        if (!placement.equals(MAIN) && !placement.equals(LEAST_LOADED)) {
            throw new IllegalArgumentException("'placement' must be " + MAIN + " or " + LEAST_LOADED);
        }
        if (placement.equals(LEAST_LOADED) && out.values().stream().allMatch(Entry::lost)) {
            throw new IllegalArgumentException("'placement: " + LEAST_LOADED + "' needs at least one docker host that is not lost");
        }
        return new Config(main, placement, List.copyOf(out.values()));
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.path(key);
        if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        if (!v.isTextual()) throw new IllegalArgumentException("'" + key + "' must be text");
        return v.asText().strip();
    }

    /**
     * Stores the list.
     *
     * @param inUse names of entries users still point at: removing one of them is refused
     * @throws IllegalArgumentException for an invalid list, or one that drops an entry in use
     * @throws IllegalStateException    when there is no settings sink
     */
    public Config put(JsonNode json, java.util.Set<String> inUse) {
        if (sink == null) throw new IllegalStateException("The docker hosts are read-only: no settings store");
        Config next = parse(json);
        for (String used : inUse) {
            if (next.find(used).isEmpty()) {
                throw new IllegalArgumentException("Docker host '" + used + "' is the override of a user: change that user first");
            }
        }
        sink.put(SECTION, next.toJson());
        return next;
    }

    /** Drops the list. @return whether there was one */
    public boolean reset(java.util.Set<String> inUse) {
        if (sink == null) throw new IllegalStateException("The docker hosts are read-only: no settings store");
        if (!inUse.isEmpty()) {
            throw new IllegalArgumentException("Docker host '" + inUse.iterator().next() + "' is the override of a user: change that user first");
        }
        return sink.remove(SECTION);
    }

    /** The entry a name stands for, with its password resolved from the environment. */
    public Optional<DockerHostSpec> spec(String name) {
        return current().find(name).map(this::spec);
    }

    /** Every entry of the allowlist, passwords resolved. */
    public List<DockerHostSpec> all() {
        return current().hosts().stream().map(this::spec).toList();
    }

    private DockerHostSpec spec(Entry e) {
        String pw = e.trustStorePassword() == null ? null : env.apply(e.trustStorePassword().substring(4));
        return new DockerHostSpec(e.name(), e.host(), e.trustStore(), pw, e.allowInsecure());
    }

    /** The hosts a user without an override is placed on: every entry not lost with {@code least-loaded}, else none. */
    public List<DockerHostSpec> pool() {
        Config c = current();
        return c.leastLoaded() ? c.hosts().stream().filter(e -> !e.lost()).map(this::spec).toList() : List.of();
    }

    /** The endpoints of the entries marked lost. */
    public java.util.Set<String> lostHosts() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Entry e : current().hosts()) if (e.lost()) out.add(e.host());
        return out;
    }

    /**
     * Marks an entry lost (or, with {@code lost} false, usable again) and stores the list.
     *
     * @return the entry
     * @throws IllegalArgumentException for an unknown name, the main host, or the last host of the pool
     * @throws IllegalStateException    when there is no settings sink
     */
    public DockerHostSpec markLost(String name, boolean lost) {
        if (sink == null) throw new IllegalStateException("The docker hosts are read-only: no settings store");
        Config c = current();
        if (c.find(name).isEmpty()) throw new IllegalArgumentException("Unknown docker host '" + name + "'");
        Config next = parse(c.withLost(name, lost).toJson());
        sink.put(SECTION, next.toJson());
        return spec(next.find(name).orElseThrow());
    }

    /** Whether the entry {@code name} is marked lost. */
    public boolean lost(String name) {
        return current().find(name).map(Entry::lost).orElse(false);
    }

    /** The override a user's settings name; null when none. */
    public static String overrideOf(User u) {
        try {
            JsonNode v = new com.fasterxml.jackson.databind.ObjectMapper().readTree(u.settings()).path(USER_KEY);
            return v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * The host of each user id: their override if it still names an entry, else the main one, else null (the
     * process's DOCKER_HOST). With {@code least-loaded} a user without an override gets null here and the sandbox
     * places them on a host of {@link #pool()}. An override that no longer names an entry, or names a lost one, is
     * ignored, never used as a URL.
     */
    public Function<String, DockerHostSpec> forUsers(UserRepository users) {
        return id -> {
            Config c = current();
            String name = id == null || users == null ? null : users.find(id).map(DockerHostSettings::overrideOf).orElse(null);
            Optional<Entry> e = name != null ? c.find(name).filter(x -> !x.lost()) : Optional.empty();
            if (e.isEmpty() && c.main() != null && !c.leastLoaded()) e = c.find(c.main());
            return e.map(this::spec).orElse(null);
        };
    }

    /** Names the users point at. */
    public static java.util.Set<String> inUse(List<User> all) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (User u : all) {
            String o = overrideOf(u);
            if (o != null) out.add(o);
        }
        return out;
    }

    /** The settings JSON of a user with the override set (name) or removed (null). */
    public static String withOverride(String settingsJson, String name) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            ObjectNode n = (ObjectNode) mapper.readTree(settingsJson == null || settingsJson.isBlank() ? "{}" : settingsJson);
            if (name == null) n.remove(USER_KEY); else n.put(USER_KEY, name);
            return mapper.writeValueAsString(n);
        } catch (java.io.IOException | ClassCastException e) {
            throw new IllegalArgumentException("The user settings are not an object", e);
        }
    }

    List<String> names() {
        List<String> l = new ArrayList<>();
        current().hosts().forEach(e -> l.add(e.name()));
        return l;
    }
}
