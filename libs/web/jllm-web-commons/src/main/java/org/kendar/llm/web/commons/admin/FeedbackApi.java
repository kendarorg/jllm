package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.ChatAccess;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.plugin.PluginStorage;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * In-app feedback: a thumb on an answer ({@code kind=answer}, with the chat and the message position) and a general
 * box ({@code kind=general}). Stored in the plugin storage of the host (files or SQL, whichever the instance uses) under
 * the user as owner: a user delete removes it with the rest of their data and it is part of their export. Nothing else
 * is collected: no usage analytics, no page views. Administrators list and export it ({@code /api/admin/feedback},
 * {@code .csv}).
 */
public class FeedbackApi {

    /** The plugin id of the store. */
    public static final String PLUGIN = "jllm-feedback";
    /** The collection. */
    public static final String COLLECTION = "feedback";
    /** Most entries one user keeps (older are not removed: new ones are refused with 429). */
    public static final int MAX_PER_USER = 500;
    /** Longest comment. */
    public static final int MAX_COMMENT = 2000;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS").withZone(ZoneOffset.UTC);

    private final AgentHarness harness;
    private final ChatAccess access;
    private final Clock clock;

    public FeedbackApi(AgentHarness harness, ChatAccess access, Clock clock) {
        this.harness = harness;
        this.access = access;
        this.clock = clock;
    }

    private PluginStorage store() {
        return harness.services().lookup(PluginStorages.class)
                .orElseThrow(() -> new ApiException(404, "Feedback is not available: no plugin storage")).forPlugin(PLUGIN);
    }

    /**
     * {@code POST /api/feedback}: {@code {kind: answer|general, rating: up|down, comment, chatId, messageIndex}}. An
     * answer needs a rating and a chat the user can see; a general entry needs a comment (a rating is optional).
     */
    public Map<String, Object> submit(Map<String, Object> body, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        String kind = Api.text(body, "kind");
        if (!"answer".equals(kind) && !"general".equals(kind)) throw new ApiException(400, "kind must be answer or general");
        String rating = Api.text(body, "rating");
        if (rating != null && !rating.isBlank() && !rating.equals("up") && !rating.equals("down")) {
            throw new ApiException(400, "rating must be up or down");
        }
        rating = rating == null || rating.isBlank() ? null : rating;
        String comment = Api.text(body, "comment");
        comment = comment == null || comment.isBlank() ? null : comment.strip();
        if (comment != null && comment.length() > MAX_COMMENT) throw new ApiException(400, "comment is longer than " + MAX_COMMENT + " characters");
        ObjectNode doc = MAPPER.createObjectNode();
        Instant now = clock.instant();
        String id = STAMP.format(now) + "-" + UUID.randomUUID().toString().substring(0, 8);
        doc.put("id", id).put("user", user.id()).put("kind", kind).put("at", now.toString());
        if (kind.equals("answer")) {
            if (rating == null) throw new ApiException(400, "rating is required for an answer");
            String chatId = Api.text(body, "chatId");
            var chat = chatId == null ? java.util.Optional.<org.kendar.llm.harness.session.ChatSessionData>empty()
                    : harness.sessions().find(chatId);
            if (chat.isEmpty() || !access.canSee(user, chat.get())) throw new ApiException(404, "Unknown chat");
            doc.put("chatId", chatId);
            Object idx = body.get("messageIndex");
            if (idx instanceof Number n && n.intValue() >= 0) doc.put("messageIndex", n.intValue());
        } else if (comment == null) {
            throw new ApiException(400, "comment is required");
        }
        if (rating != null) doc.put("rating", rating);
        if (comment != null) doc.put("comment", comment);
        PluginStorage st = store();
        if (st.ids(user.id(), COLLECTION).size() >= MAX_PER_USER) throw new ApiException(429, "Feedback limit reached");
        st.put(user.id(), COLLECTION, id, doc);
        return Map.of("saved", true, "id", id);
    }

    private List<JsonNode> entries(String kind) {
        List<JsonNode> all = new ArrayList<>();
        PluginStorage st = store();
        for (String owner : st.owners(COLLECTION)) {
            for (String id : st.ids(owner, COLLECTION)) {
                st.get(owner, COLLECTION, id).ifPresent(d -> {
                    if (kind == null || kind.isBlank() || kind.equals(d.path("kind").asText())) all.add(d);
                });
            }
        }
        all.sort(Comparator.comparing((JsonNode d) -> d.path("id").asText()).reversed());
        return all;
    }

    /** {@code GET /api/admin/feedback?kind=&limit=}: newest first (default 200, at most 5000). */
    public Map<String, Object> list(String kind, Integer limit) {
        int max = limit == null || limit <= 0 ? 200 : Math.min(limit, 5000);
        List<JsonNode> all = entries(kind);
        long up = all.stream().filter(d -> "up".equals(d.path("rating").asText())).count();
        long down = all.stream().filter(d -> "down".equals(d.path("rating").asText())).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        out.put("up", up);
        out.put("down", down);
        out.put("entries", all.size() > max ? all.subList(0, max) : all);
        return out;
    }

    static final List<String> COLUMNS = List.of("id", "at", "user", "kind", "rating", "chatId", "messageIndex", "comment");

    /** {@code GET /api/admin/feedback.csv}: every entry (up to 5000), RFC 4180, formula cells prefixed. */
    public String csv(String kind) {
        StringBuilder sb = new StringBuilder(String.join(",", COLUMNS)).append("\r\n");
        List<JsonNode> all = entries(kind);
        for (JsonNode d : all.size() > 5000 ? all.subList(0, 5000) : all) {
            boolean first = true;
            for (String c : COLUMNS) {
                if (!first) sb.append(',');
                first = false;
                JsonNode v = d.path(c);
                sb.append(UsageApi.cell(v.isMissingNode() || v.isNull() ? null : v.isNumber() ? v.numberValue() : v.asText()));
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }
}
