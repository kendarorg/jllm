package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.users.FileUserRepository;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Group 6 (web): the users, as one file each under the draft's {@code webauth/users} folder. A password account needs a
 * password when it is created; an empty password on an existing one keeps the stored hash. The default password (the
 * user id) and short passwords are refused. In OIDC mode users are created at their first sign-in, so the wizard only
 * changes the users it already has.
 */
public final class UserGroup {

    public ObjectNode get(DraftService drafts) {
        boolean web = !IntegrationGroup.cliInterface(drafts);
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("web", web);
        out.put("authMode", authMode(drafts));
        ArrayNode roles = out.putArray("roles");
        roleNames(drafts).forEach(roles::add);
        ArrayNode users = out.putArray("users");
        if (web) {
            drafts.users().all().forEach(user -> users.add(view(user)));
        }
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        if (IntegrationGroup.cliInterface(drafts)) {
            throw SetupException.badRequest("The command-line interface has no users");
        }
        String authMode = authMode(drafts);
        Set<String> roles = new HashSet<>(roleNames(drafts));
        ArrayNode input = Fields.array(Fields.object(body, "The users").get("users"), "users");
        FileUserRepository repo = drafts.users();
        Map<String, User> existing = new HashMap<>();
        repo.all().forEach(user -> existing.put(user.id(), user));

        List<Entry> next = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode raw : input) {
            Entry entry = check(raw, authMode, roles);
            if (!ids.add(entry.id())) {
                throw SetupException.badRequest("Two users have the id '" + entry.id() + "'");
            }
            if (!existing.containsKey(entry.id()) && !"oidc".equals(authMode) && entry.password() == null) {
                throw SetupException.badRequest("User " + entry.id() + " needs a password");
            }
            if (!existing.containsKey(entry.id()) && "oidc".equals(authMode)) {
                throw SetupException.badRequest("User " + entry.id() + " cannot be added here: with OIDC, users are "
                        + "created at their first sign-in");
            }
            next.add(entry);
        }
        existing.keySet().stream()
                .filter(id -> !ids.contains(id))
                .forEach(repo::delete);
        for (Entry entry : next) {
            apply(repo, entry, existing.containsKey(entry.id()));
        }
    }

    private static void apply(FileUserRepository repo, Entry entry, boolean exists) {
        String hash = entry.password() == null ? null : PasswordHasher.hash(entry.password());
        if (exists) {
            repo.setName(entry.id(), entry.name());
            repo.setRole(entry.id(), entry.role());
            repo.setEmail(entry.id(), entry.email());
            repo.setExpiry(entry.id(), entry.expiresAt());
            if (hash != null) {
                repo.setPassword(entry.id(), hash);
            }
        } else {
            repo.create(entry.id(), entry.name(), entry.role(), hash, entry.email());
            repo.setExpiry(entry.id(), entry.expiresAt());
        }
        if (entry.disabledTools() != null) {
            repo.setDisabledTools(entry.id(), entry.disabledTools());
        }
        if (entry.disabledSkills() != null) {
            repo.setDisabledSkills(entry.id(), entry.disabledSkills());
        }
    }

    /**
     * One user as the wizard keeps it. {@code password} is clear text, hashed on apply, and null when kept; the disabled
     * lists are null when the request leaves them out.
     */
    record Entry(String id, String name, String role, String email, Instant expiresAt, String password,
                 List<String> disabledTools, List<String> disabledSkills) {
    }

    static Entry check(JsonNode raw, String authMode, Set<String> roles) {
        ObjectNode in = Fields.object(raw, "A user");
        String id = Fields.text(in, "id");
        if (id == null || !UserRepository.validId(id)) {
            throw SetupException.badRequest("A user id is 1 to 64 of a-z, 0-9, '_' or '-'");
        }
        String role = Fields.text(in, "role");
        if (role == null || !roles.contains(role)) {
            throw SetupException.badRequest("User " + id + " needs a role from the list");
        }
        String name = Fields.text(in, "name");
        String email = Fields.text(in, "email");
        Instant expiresAt = expiry(id, Fields.text(in, "expiresAt"));
        if (expiresAt != null && User.ADMIN_ROLE.equals(role)) {
            throw SetupException.badRequest("The administrator never expires: leave the expiry of " + id + " empty");
        }
        String password = "oidc".equals(authMode) ? null : Fields.text(in, "password");
        if (password != null) {
            checkPassword(id, password);
        }
        return new Entry(id, name == null ? id : name, role, email, expiresAt, password,
                list(in, "disabledTools"), list(in, "disabledSkills"));
    }

    /** The list from the request when present, null (keep the stored list) when absent. */
    private static List<String> list(ObjectNode in, String key) {
        if (!in.has(key)) {
            return null;
        }
        JsonNode node = in.get(key);
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull()) {
            return out;
        }
        if (!node.isArray()) {
            throw SetupException.badRequest("'" + key + "' must be a list");
        }
        node.forEach(item -> {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw SetupException.badRequest("'" + key + "' holds text entries only");
            }
            out.add(item.asText().strip());
        });
        return out;
    }

    private static void checkPassword(String id, String password) {
        if (password.length() < PasswordHasher.MIN_LENGTH || password.length() > 256) {
            throw SetupException.badRequest("The password of " + id + " must be " + PasswordHasher.MIN_LENGTH
                    + " to 256 characters");
        }
        if (PasswordHasher.defaultPassword(id).equals(password)) {
            throw SetupException.badRequest("The password of " + id + " cannot be the user id");
        }
    }

    private static Instant expiry(String id, String text) {
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw SetupException.badRequest("The expiry of " + id + " must be an ISO-8601 instant, for example 2027-06-30T00:00:00Z");
        }
    }

    private static String authMode(DraftService drafts) {
        return drafts.choices().map(WizardChoices::authMode).orElse("password");
    }

    /** Roles of the draft plus the built-in administrator role, which jllm always has. */
    private static List<String> roleNames(DraftService drafts) {
        List<String> out = new ArrayList<>();
        out.add(User.ADMIN_ROLE);
        drafts.roles().all().stream()
                .filter(role -> !role.fixed())
                .forEach(role -> out.add(role.name()));
        return out;
    }

    private static ObjectNode view(User user) {
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("id", user.id());
        out.put("name", user.name());
        out.put("role", user.role());
        out.put("email", user.email());
        out.put("expiresAt", user.expiresAt() == null ? null : user.expiresAt().toString());
        out.set("disabledTools", Fields.MAPPER.valueToTree(user.disabledTools()));
        out.set("disabledSkills", Fields.MAPPER.valueToTree(user.disabledSkills()));
        return out;
    }
}
