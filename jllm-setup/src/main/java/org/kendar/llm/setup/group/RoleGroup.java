package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.permission.ToolPermission;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.web.commons.admin.ImageSettings;
import org.kendar.llm.web.commons.limits.RoleLimits;
import org.kendar.llm.web.commons.users.Permissions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Group 5 (web): the roles, as one file each under the draft's {@code webauth/permissions} folder, the layout jllm reads.
 * Each role is checked by the same constructors and parsers jllm uses; sandbox images must be on the catalog of group 4
 * with the mode the sandbox kind needs. Spend limits are the {@code cost-budget} setting, rate limits the {@code limits}
 * setting. A field the request leaves out keeps the stored value, so imported roles keep what the form does not show;
 * {@code null} clears a field. A role a user still holds cannot be removed.
 */
public final class RoleGroup {

    static final List<String> APPROVALS = List.of("ask", "always", "off", "whitelist");
    /** Settings the form edits through its own fields; the free-form settings never carry them. */
    private static final Set<String> OWNED = Set.of(Role.SANDBOX, Role.COST_BUDGET, RoleLimits.SETTING);

    public ObjectNode get(DraftService drafts) {
        boolean web = !IntegrationGroup.cliInterface(drafts);
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("web", web);
        ArrayNode roles = out.putArray("roles");
        if (web) {
            drafts.roles().all().stream()
                    .filter(role -> !role.fixed())
                    .forEach(role -> roles.add(view(role)));
        }
        ArrayNode images = out.putArray("images");
        CatalogGroup.stored(drafts).images().forEach(entry -> images.addObject()
                .put("name", entry.name())
                .put("mode", entry.mode()));
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        if (IntegrationGroup.cliInterface(drafts)) {
            throw SetupException.badRequest("The command-line interface has one default role; roles are not set here");
        }
        ArrayNode input = Fields.array(Fields.object(body, "The roles").get("roles"), "roles");
        ImageSettings.Config catalog = CatalogGroup.stored(drafts);
        var roles = drafts.roles();
        Map<String, Role> stored = new LinkedHashMap<>();
        roles.all().stream().filter(role -> !role.fixed()).forEach(role -> stored.put(role.name(), role));
        Set<String> names = new HashSet<>();
        List<Role> next = new ArrayList<>();
        for (JsonNode raw : input) {
            String name = Fields.text(Fields.object(raw, "A role"), "name");
            Role role = check(raw, catalog, name == null ? null : stored.get(name));
            if (!names.add(role.name())) {
                throw SetupException.badRequest("Two roles are named '" + role.name() + "'");
            }
            next.add(role);
        }
        List<String> removed = stored.keySet().stream().filter(name -> !names.contains(name)).toList();
        Set<String> removedSet = new HashSet<>(removed);
        List<String> held = drafts.users().all().stream()
                .filter(user -> removedSet.contains(user.role()))
                .map(user -> user.id() + " (" + user.role() + ")")
                .toList();
        if (!held.isEmpty()) {
            throw SetupException.badRequest("These users hold a role that would be removed: " + String.join(", ", held)
                    + ". Change their role in group 6 first.");
        }
        next.forEach(roles::save);
        removed.forEach(roles::delete);
    }

    /** One role as the wizard keeps it. {@code previous} is the stored role of the same name, or null when new. */
    static Role check(JsonNode raw, ImageSettings.Config catalog, Role previous) {
        ObjectNode in = Fields.object(raw, "A role");
        String name = Fields.text(in, "name");
        if (name == null || !Permissions.validName(name)) {
            throw SetupException.badRequest("A role needs a name: lower-case letters, digits, '_' or '-', up to 64 characters");
        }
        if (User.ADMIN_ROLE.equals(name)) {
            throw SetupException.badRequest("'admin' is the built-in administrator role and cannot be set here");
        }
        Map<String, JsonNode> settings = new LinkedHashMap<>();
        JsonNode sandbox = sandbox(in, name, previous, catalog);
        if (sandbox != null) {
            settings.put(Role.SANDBOX, sandbox);
        }
        JsonNode budget = keep(in, "costBudget", previous == null ? null : previous.setting(Role.COST_BUDGET));
        if (budget != null) {
            settings.put(Role.COST_BUDGET, parseOrFail(name, "spend limit", () -> CostBudget.parse(budget)).toJson());
        }
        JsonNode limits = keep(in, "limits", previous == null ? null : previous.setting(RoleLimits.SETTING));
        if (limits != null) {
            settings.put(RoleLimits.SETTING, parseOrFail(name, "rate limits", () -> RoleLimits.parse(limits)).toJson());
        }
        otherSettings(in, name, previous, settings);
        Map<String, ToolPermission> permissions = in.has("toolPermissions")
                ? permissions(in.get("toolPermissions"), name)
                : previous == null ? Map.of() : previous.toolPermissions();
        List<String> tools = tools(in, name);
        String approval = approval(in, name);
        boolean readOnly = in.path("readOnly").asBoolean(false);
        boolean unattended = in.path("unattended").asBoolean(false);
        return parseOrFail(name, "role", () -> new Role(name, tools, readOnly, approval, unattended, permissions, settings));
    }

    /** The field from the request when present ({@code null} clears it); otherwise the stored value. */
    private static JsonNode keep(ObjectNode in, String key, JsonNode stored) {
        if (!in.has(key)) {
            return stored;
        }
        JsonNode value = in.get(key);
        return value == null || value.isNull() ? null : value;
    }

    private static JsonNode sandbox(ObjectNode in, String name, Role previous, ImageSettings.Config catalog) {
        JsonNode stored = previous == null ? null : previous.setting(Role.SANDBOX);
        if (!in.has("sandbox")) {
            return stored;
        }
        JsonNode given = in.get("sandbox");
        if (given == null || given.isNull()) {
            return null;
        }
        ObjectNode merged = Fields.object(given, "The sandbox of role " + name).deepCopy();
        if (stored != null) {
            // limits and cleanup are not in the form: keep them from the stored sandbox
            for (String key : List.of("limits", "cleanup")) {
                if (!merged.has(key) && stored.has(key)) {
                    merged.set(key, stored.get(key));
                }
            }
        }
        RoleSandbox parsed = parseOrFail(name, "sandbox", () -> RoleSandbox.parse(merged));
        checkImages(name, parsed, catalog);
        return parsed.toJson();
    }

    private static void otherSettings(ObjectNode in, String name, Role previous, Map<String, JsonNode> settings) {
        if (!in.has("otherSettings")) {
            if (previous != null) {
                previous.settings().forEach((key, value) -> {
                    if (!OWNED.contains(key)) {
                        settings.put(key, value);
                    }
                });
            }
            return;
        }
        JsonNode given = in.get("otherSettings");
        if (given == null || given.isNull()) {
            return;
        }
        Fields.object(given, "The other settings of role " + name).fields().forEachRemaining(entry -> {
            if (OWNED.contains(entry.getKey())) {
                throw SetupException.badRequest("Role " + name + ": '" + entry.getKey() + "' is set by its own field");
            }
            settings.put(entry.getKey(), entry.getValue());
        });
    }

    private static Map<String, ToolPermission> permissions(JsonNode node, String name) {
        Map<String, ToolPermission> out = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return out;
        }
        Fields.object(node, "The tool permissions of role " + name).fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) {
                throw SetupException.badRequest("Role " + name + ": the permission of '" + entry.getKey() + "' must be text");
            }
            out.put(entry.getKey(), parseOrFail(name, "tool permission",
                    () -> ToolPermission.parse(entry.getValue().asText())));
        });
        return out;
    }

    private static String approval(ObjectNode in, String name) {
        String approval = Fields.text(in, "approval");
        if (approval == null) {
            return "ask";
        }
        if (!APPROVALS.contains(approval)) {
            throw SetupException.badRequest("Approval of role " + name + " must be one of " + String.join(", ", APPROVALS));
        }
        return approval;
    }

    private static List<String> tools(ObjectNode in, String name) {
        JsonNode list = in.get("tools");
        if (list == null || !list.isArray() || list.isEmpty()) {
            throw SetupException.badRequest("Role " + name + " needs at least one tool pattern, for example * for all tools");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode t : list) {
            if (!t.isTextual() || t.asText().isBlank() || t.asText().length() > 200) {
                throw SetupException.badRequest("Role " + name + ": each tool pattern is text of 1 to 200 characters");
            }
            out.add(t.asText().strip());
        }
        return out;
    }

    private static void checkImages(String name, RoleSandbox sandbox, ImageSettings.Config catalog) {
        String mode = ImageSettings.modeOf(sandbox.kind());
        for (String image : sandbox.images()) {
            ImageSettings.Entry entry = catalog.find(image).orElseThrow(() -> SetupException.badRequest(
                    "Role " + name + ": image '" + image + "' is not in the image catalog (group 4)"));
            if (!entry.mode().equals(mode)) {
                throw SetupException.badRequest("Role " + name + ": image '" + image + "' has mode " + entry.mode()
                        + ", but a " + sandbox.kind().wire() + " role needs " + mode);
            }
        }
    }

    private static <T> T parseOrFail(String role, String what, Supplier<T> parse) {
        try {
            return parse.get();
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest("Role " + role + " " + what + " is not valid: " + e.getMessage());
        }
    }

    private static ObjectNode view(Role role) {
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("name", role.name());
        out.set("tools", Fields.MAPPER.valueToTree(role.tools()));
        out.put("readOnly", role.readOnly());
        out.put("approval", role.approval());
        out.put("unattended", role.unattended());
        ObjectNode permissions = out.putObject("toolPermissions");
        role.toolPermissions().forEach((pattern, permission) -> permissions.put(pattern, permission.name().toLowerCase()));
        out.set("sandbox", role.setting(Role.SANDBOX));
        out.set("costBudget", role.setting(Role.COST_BUDGET));
        out.set("limits", role.setting(RoleLimits.SETTING));
        ObjectNode other = out.putObject("otherSettings");
        role.settings().forEach((key, value) -> {
            if (!OWNED.contains(key)) {
                other.set(key, value.deepCopy());
            }
        });
        return out;
    }
}
