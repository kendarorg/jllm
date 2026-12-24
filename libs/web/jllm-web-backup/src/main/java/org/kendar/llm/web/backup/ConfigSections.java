package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.auth.FlowToolSwitches;
import org.kendar.llm.harness.auth.UserLimits;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.permission.ToolPermission;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.settings.AgentSettings;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.settings.InstructionRepository.Scope;
import org.kendar.llm.web.commons.MaintenanceState;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The sections of the configuration: settings (with agents and instructions), roles, users, skills, plugin storage. */
final class ConfigSections {

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private ConfigSections() {
    }

    // =========================================================================================== settings

    static final class SettingsSection extends Section {
        private final Stores s;

        SettingsSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "settings";
        }

        private record Model(JsonNode settings, ArrayNode agents, ArrayNode instructions) {
        }

        private Model model() {
            ObjectNode settings = F.objectNode();
            settings.set("document", s.config().settingsDocument());
            ObjectNode stored = settings.putObject("stored");
            new java.util.TreeMap<>(s.sink().sections()).forEach((k, v) -> {
                if (!k.equals(MaintenanceState.SECTION) && !k.equals(org.kendar.llm.web.commons.RunsSwitch.SECTION)) stored.set(k, v);
            });
            ArrayNode agents = F.arrayNode();
            s.config().agents().all().stream().sorted(java.util.Comparator.comparing(AgentSettings::name))
                    .forEach(a -> agents.add(Archive.MAPPER.valueToTree(a)));
            ArrayNode instr = F.arrayNode();
            InstructionRepository repo = s.config().instructions();
            Set<String> roles = new LinkedHashSet<>();
            s.permissions().roles().forEach(r -> roles.add(r.name()));
            Set<String> users = new LinkedHashSet<>();
            s.users().all().forEach(u -> users.add(u.id()));
            for (Scope sc : Scope.values()) {
                List<String> owners = switch (sc) {
                    case SYSTEM, GLOBAL -> List.of("");
                    case ROLE -> List.copyOf(roles);
                    case USER -> List.copyOf(users);
                };
                for (String owner : owners) {
                    for (var i : repo.list(sc, owner)) {
                        instr.add(F.objectNode().put("scope", sc.name()).put("owner", i.owner()).put("name", i.name())
                                .put("content", i.content()));
                    }
                }
            }
            return new Model(settings, agents, instr);
        }

        private static Map<String, String> items(Model m) {
            Map<String, String> out = new LinkedHashMap<>();
            out.put("document", canon(m.settings().get("document")));
            m.settings().get("stored").fields().forEachRemaining(e -> out.put("stored:" + e.getKey(), canon(e.getValue())));
            for (JsonNode a : m.agents()) out.put("agent:" + a.get("name").asText(), canon(a));
            for (JsonNode i : m.instructions()) {
                out.put("instruction:" + i.get("scope").asText() + "/" + i.get("owner").asText() + "/" + i.get("name").asText(),
                        i.get("content").asText());
            }
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            Model m = model();
            w.json("settings.json", m.settings());
            w.json("agents.json", m.agents());
            w.json("instructions.json", m.instructions());
            return items(m).size();
        }

        @Override
        Map<String, String> current() {
            return items(model());
        }

        private Model read(Archive.Reader r) throws IOException {
            JsonNode settings = r.json("settings.json");
            if (!settings.has("document") || !settings.path("stored").isObject()) throw new IOException("settings.json is not valid");
            JsonNode agents = r.json("agents.json");
            JsonNode instr = r.json("instructions.json");
            if (!agents.isArray() || !instr.isArray()) throw new IOException("agents.json or instructions.json is not valid");
            return new Model(settings, (ArrayNode) agents, (ArrayNode) instr);
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            return items(read(r));
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            Model in = read(r);
            Model cur = model();
            boolean replace = ctx.mode() == Mode.REPLACE;
            // the global settings document
            JsonNode doc = in.settings().get("document");
            if (!replace && doc.isObject() && cur.settings().get("document").isObject()) {
                ObjectNode merged = ((ObjectNode) cur.settings().get("document")).deepCopy();
                doc.fields().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
                doc = merged;
            }
            s.config().putSettings(doc);
            // the stored sections
            Set<String> keep = new LinkedHashSet<>();
            in.settings().get("stored").fields().forEachRemaining(e -> {
                s.sink().put(e.getKey(), e.getValue());
                keep.add(e.getKey());
            });
            if (replace) {
                cur.settings().get("stored").fieldNames().forEachRemaining(n -> {
                    if (!keep.contains(n)) s.sink().remove(n);
                });
            }
            // agents
            Set<String> agents = new LinkedHashSet<>();
            for (JsonNode a : in.agents()) {
                try {
                    s.config().agents().write(Archive.MAPPER.treeToValue(a, AgentSettings.class));
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IOException("agents.json: " + e.getMessage(), e);
                }
                agents.add(a.get("name").asText());
            }
            if (replace) {
                for (JsonNode a : cur.agents()) if (!agents.contains(a.get("name").asText())) s.config().agents().delete(a.get("name").asText());
            }
            // instructions
            InstructionRepository repo = s.config().instructions();
            Set<String> have = new LinkedHashSet<>();
            for (JsonNode i : in.instructions()) {
                Scope sc = Scope.valueOf(i.get("scope").asText());
                repo.write(sc, i.get("owner").asText(), i.get("name").asText(), i.get("content").asText());
                have.add(sc + "/" + i.get("owner").asText() + "/" + i.get("name").asText());
            }
            if (replace) {
                for (JsonNode i : cur.instructions()) {
                    String k = i.get("scope").asText() + "/" + i.get("owner").asText() + "/" + i.get("name").asText();
                    if (!have.contains(k)) repo.delete(Scope.valueOf(i.get("scope").asText()), i.get("owner").asText(), i.get("name").asText());
                }
            }
        }
    }

    // =========================================================================================== roles

    static ObjectNode roleJson(Role r) {
        ObjectNode n = F.objectNode();
        n.put("name", r.name());
        ArrayNode tools = n.putArray("tools");
        r.tools().forEach(tools::add);
        n.put("readOnly", r.readOnly());
        n.put("approval", r.approval());
        n.put("unattended", r.unattended());
        ObjectNode perms = n.putObject("toolPermissions");
        new java.util.TreeMap<>(r.toolPermissions()).forEach((p, v) -> perms.put(p, v.name().toLowerCase(java.util.Locale.ROOT)));
        ObjectNode settings = n.putObject("settings");
        new java.util.TreeMap<>(r.settings()).forEach(settings::set);
        return n;
    }

    static Role parseRole(JsonNode n) {
        Map<String, ToolPermission> perms = new LinkedHashMap<>();
        n.path("toolPermissions").fields().forEachRemaining(e -> perms.put(e.getKey(), ToolPermission.parse(e.getValue().asText())));
        Map<String, JsonNode> settings = new LinkedHashMap<>();
        n.path("settings").fields().forEachRemaining(e -> settings.put(e.getKey(), e.getValue()));
        String name = n.path("name").asText();
        String approval = n.path("approval").asText("ask");
        if (User.ADMIN_ROLE.equals(name)) return Role.admin(approval, perms, settings);
        return new Role(name, Section.strings(n.get("tools")), n.path("readOnly").asBoolean(false), approval,
                n.path("unattended").asBoolean(false), perms, settings);
    }

    static final class RolesSection extends Section {
        private final Stores s;

        RolesSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "roles";
        }

        private ArrayNode model() {
            ArrayNode a = F.arrayNode();
            s.permissions().roles().forEach(r -> a.add(roleJson(r)));
            return a;
        }

        private static Map<String, String> items(JsonNode a) {
            Map<String, String> out = new LinkedHashMap<>();
            for (JsonNode r : a) out.put(r.get("name").asText(), canon(r));
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            ArrayNode a = model();
            w.json("roles.json", a);
            return a.size();
        }

        @Override
        Map<String, String> current() {
            return items(model());
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            JsonNode a = r.json("roles.json");
            if (!a.isArray()) throw new IOException("roles.json is not valid");
            for (JsonNode n : a) {
                try {
                    parseRole(n);
                } catch (RuntimeException e) {
                    throw new IOException("roles.json: role " + n.path("name").asText() + ": " + e.getMessage(), e);
                }
            }
            return items(a);
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            for (JsonNode n : r.json("roles.json")) s.permissions().save(parseRole(n));
        }

        @Override
        void finish(Archive.Reader r, Ctx ctx) throws IOException {
            if (ctx.mode() != Mode.REPLACE) return;
            Set<String> keep = items(r.json("roles.json")).keySet();
            for (Role role : s.permissions().roles()) {
                if (!role.fixed() && !keep.contains(role.name())) s.permissions().delete(role.name());
            }
        }
    }

    // =========================================================================================== users

    static ObjectNode userJson(User u) {
        ObjectNode n = F.objectNode();
        n.put("id", u.id());
        n.put("name", u.name());
        n.put("role", u.role());
        if (u.password() != null) n.put("password", u.password());
        if (u.externalId() != null) n.put("externalId", u.externalId());
        if (u.email() != null) n.put("email", u.email());
        n.set("credentials", Archive.MAPPER.valueToTree(new java.util.TreeMap<>(u.credentials())));
        n.set("disabledTools", Archive.MAPPER.valueToTree(u.disabledTools()));
        n.set("disabledSkills", Archive.MAPPER.valueToTree(u.disabledSkills()));
        n.put("settings", u.settings());
        n.set("limits", u.limits().toJson());
        n.set("flowTools", u.flowTools().toJson());
        if (u.expiresAt() != null) n.put("expiresAt", u.expiresAt().toString());
        return n;
    }

    static final class UsersSection extends Section {
        private final Stores s;

        UsersSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "users";
        }

        private ArrayNode model() {
            ArrayNode a = F.arrayNode();
            s.users().all().stream().sorted(java.util.Comparator.comparing(User::id)).forEach(u -> a.add(userJson(u)));
            return a;
        }

        private static Map<String, String> items(JsonNode a) {
            Map<String, String> out = new LinkedHashMap<>();
            for (JsonNode u : a) out.put(u.get("id").asText(), canon(u));
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            ArrayNode a = model();
            w.json("users.json", a);
            return a.size();
        }

        @Override
        Map<String, String> current() {
            return items(model());
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            JsonNode a = r.json("users.json");
            if (!a.isArray()) throw new IOException("users.json is not valid");
            for (JsonNode u : a) {
                if (!org.kendar.llm.harness.identity.UserRepository.validId(u.path("id").asText(null))) {
                    throw new IOException("users.json: invalid user id " + u.path("id").asText());
                }
            }
            return items(a);
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            JsonNode a = r.json("users.json");
            Set<String> keep = new LinkedHashSet<>();
            for (JsonNode n : a) {
                String id = n.get("id").asText();
                keep.add(id);
                String ext = text(n, "externalId");
                if (!s.users().exists(id)) {
                    if (ext != null) s.users().createExternal(id, text(n, "name"), text(n, "role"), text(n, "email"), ext);
                    else s.users().create(id, text(n, "name"), text(n, "role"), text(n, "password"), text(n, "email"));
                } else {
                    s.users().setName(id, text(n, "name"));
                    s.users().setRole(id, text(n, "role"));
                    s.users().setEmail(id, text(n, "email"));
                    s.users().setExternalId(id, ext); // null clears it
                    s.users().setPassword(id, text(n, "password")); // null: back to no password, as it was
                }
                Map<String, Map<String, String>> credentials = new LinkedHashMap<>();
                n.path("credentials").fields().forEachRemaining(e -> {
                    Map<String, String> headers = new LinkedHashMap<>();
                    e.getValue().fields().forEachRemaining(h -> headers.put(h.getKey(), h.getValue().asText()));
                    credentials.put(e.getKey(), headers);
                });
                s.users().setCredentials(id, credentials);
                s.users().setDisabledTools(id, strings(n.get("disabledTools")));
                s.users().setDisabledSkills(id, strings(n.get("disabledSkills")));
                s.users().setSettings(id, n.path("settings").asText("{}"));
                s.users().setLimits(id, UserLimits.fromJson(n.get("limits")));
                s.users().setFlowTools(id, FlowToolSwitches.fromJson(n.get("flowTools")));
                s.users().setExpiry(id, text(n, "expiresAt") == null ? null : Instant.parse(text(n, "expiresAt")));
            }
            if (ctx.mode() == Mode.REPLACE) {
                for (User u : s.users().all()) {
                    if (keep.contains(u.id())) continue;
                    s.users().delete(u.id());
                    s.sessions().revokeUser(u.id(), null);
                }
            }
        }
    }

    // =========================================================================================== skills

    static final class SkillsSection extends Section {
        private final Stores s;

        SkillsSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "skills";
        }

        private Map<String, ObjectNode> model() {
            Map<String, ObjectNode> out = new java.util.TreeMap<>();
            for (SkillRepository.Skill k : s.skills().global()) out.put("skills/global/" + k.name() + ".json", skill(k));
            for (User u : s.users().all()) {
                for (SkillRepository.Skill k : s.skills().own(u.id())) {
                    out.put("skills/user/" + u.id() + "/" + k.name() + ".json", skill(k));
                }
            }
            return out;
        }

        private static ObjectNode skill(SkillRepository.Skill k) {
            return F.objectNode().put("name", k.name()).put("description", k.description()).put("content", k.content());
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            Map<String, ObjectNode> m = model();
            for (var e : m.entrySet()) w.json(e.getKey(), e.getValue());
            return m.size();
        }

        @Override
        Map<String, String> current() {
            Map<String, String> out = new LinkedHashMap<>();
            model().forEach((k, v) -> out.put(k, canon(v)));
            return out;
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            Map<String, String> out = new LinkedHashMap<>();
            for (String n : r.names("skills/")) {
                parseName(n);
                out.put(n, canon(r.json(n)));
            }
            return out;
        }

        /** {global, null, skillName} or {user, id, skillName}. */
        private static String[] parseName(String entry) throws IOException {
            String[] p = entry.split("/");
            boolean global = p.length == 3 && p[1].equals("global");
            boolean user = p.length == 4 && p[1].equals("user");
            if (!(global || user) || !p[p.length - 1].endsWith(".json")) throw new IOException("Unexpected skill entry " + entry);
            String skill = p[p.length - 1].substring(0, p[p.length - 1].length() - 5);
            if (!SkillRepository.validName(skill) || (user && !org.kendar.llm.harness.identity.UserRepository.validId(p[2]))) {
                throw new IOException("Unexpected skill entry " + entry);
            }
            return new String[]{global ? "global" : "user", user ? p[2] : null, skill};
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            Set<String> keep = new LinkedHashSet<>();
            for (String n : r.names("skills/")) {
                String[] p = parseName(n);
                JsonNode k = r.json(n);
                if (p[0].equals("global")) s.skills().writeGlobal(p[2], text(k, "description"), text(k, "content"));
                else if (s.users().exists(p[1])) s.skills().writeOwn(p[1], p[2], text(k, "description"), text(k, "content"));
                else continue; // the owner is not in the instance (users section skipped): nothing to attach to
                keep.add(n);
            }
            if (ctx.mode() != Mode.REPLACE) return;
            for (String n : model().keySet()) {
                if (keep.contains(n)) continue;
                String[] p = parseName(n);
                if (p[0].equals("global")) s.skills().deleteGlobal(p[2]);
                else s.skills().deleteOwn(p[1], p[2]);
            }
        }
    }

    // =========================================================================================== plugin storage

    static final class PluginStorageSection extends Section {
        private final Stores s;

        PluginStorageSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "plugin-storage";
        }

        private static String key(String plugin, String owner, String collection, String id) {
            return F.arrayNode().add(plugin).add(owner).add(collection).add(id).toString();
        }

        private ArrayNode model() {
            ArrayNode a = F.arrayNode();
            PluginStorages storages = s.config().pluginStorages();
            for (PluginStorages.Entry e : storages.allDocuments()) {
                a.add(F.objectNode().put("plugin", e.plugin()).put("owner", e.owner()).put("collection", e.collection())
                        .put("id", e.id()).set("doc", e.doc()));
            }
            return a;
        }

        private static Map<String, String> items(JsonNode a) {
            Map<String, String> out = new LinkedHashMap<>();
            for (JsonNode e : a) {
                out.put(key(e.get("plugin").asText(), e.get("owner").asText(), e.get("collection").asText(), e.get("id").asText()),
                        canon(e.get("doc")));
            }
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            ArrayNode a = model();
            w.json("plugin-storage.json", a);
            return a.size();
        }

        @Override
        Map<String, String> current() {
            return items(model());
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            JsonNode a = r.json("plugin-storage.json");
            if (!a.isArray()) throw new IOException("plugin-storage.json is not valid");
            return items(a);
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            JsonNode a = r.json("plugin-storage.json");
            PluginStorages storages = s.config().pluginStorages();
            Set<String> keep = new LinkedHashSet<>();
            for (JsonNode e : a) {
                storages.forPlugin(e.get("plugin").asText()).put(e.get("owner").asText(), e.get("collection").asText(),
                        e.get("id").asText(), e.get("doc"));
                keep.add(key(e.get("plugin").asText(), e.get("owner").asText(), e.get("collection").asText(), e.get("id").asText()));
            }
            if (ctx.mode() != Mode.REPLACE) return;
            for (JsonNode e : model()) {
                String k = key(e.get("plugin").asText(), e.get("owner").asText(), e.get("collection").asText(), e.get("id").asText());
                if (!keep.contains(k)) {
                    storages.forPlugin(e.get("plugin").asText()).delete(e.get("owner").asText(), e.get("collection").asText(),
                            e.get("id").asText());
                }
            }
        }
    }
}
