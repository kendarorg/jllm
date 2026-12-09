package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.plugin.PluginStorage;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.session.ChatSessionData;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Demo content for a new or trial user: a few global skills, one global flow and a getting-started chat. Installed by an
 * administrator ({@code POST /api/admin/demo/install}) or at startup ({@code jllm.demo.install=true}); never overwrites
 * what exists (a skill or flow of the same name is kept, so an administrator's edit stays). The chat is created for the
 * signed-in user on request ({@code POST /api/me/getting-started}), once.
 */
public class DemoContent {

    /** The skills shipped under {@code demo/skills/<name>.md}. */
    public static final List<String> SKILLS = List.of("explain-simply", "summarize-text", "draft-email");
    /** The flow shipped under {@code demo/flows/<name>.json}. */
    public static final String FLOW = "getting-started-summary";
    /** The plugin id of the flows engine (where its flows live). */
    public static final String FLOWS_PLUGIN = "jllm-workflows";
    /** Title of the getting-started chat. */
    public static final String CHAT_TITLE = "Getting started";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SkillRepository skills;
    private final AgentHarness harness;

    public DemoContent(SkillRepository skills, AgentHarness harness) {
        this.skills = skills;
        this.harness = harness;
    }

    private static String resource(String path) {
        try (InputStream in = DemoContent.class.getResourceAsStream("/demo/" + path)) {
            if (in == null) throw new IllegalStateException("Missing demo resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Parses {@code ---\ndescription: ...\n---\nbody}. */
    static String[] parseSkill(String text) {
        String t = text.replace("\r\n", "\n");
        if (!t.startsWith("---\n")) return new String[]{"", t};
        int end = t.indexOf("\n---\n", 4);
        if (end < 0) return new String[]{"", t};
        String head = t.substring(4, end);
        String desc = "";
        for (String line : head.split("\n")) if (line.startsWith("description:")) desc = line.substring(12).strip();
        return new String[]{desc, t.substring(end + 5)};
    }

    /**
     * Installs the skills and the flow that do not exist yet.
     *
     * @param flowRoles the roles the flow is shared with (null or empty: everybody)
     * @return {@code {skills: [installed], skippedSkills: [kept], flow: installed|kept|unavailable}}
     */
    public Map<String, Object> install(List<String> flowRoles) {
        List<String> done = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        for (String name : SKILLS) {
            if (skills.findGlobal(name).isPresent()) {
                kept.add(name);
                continue;
            }
            String[] p = parseSkill(resource("skills/" + name + ".md"));
            skills.writeGlobal(name, p[0], p[1]);
            done.add(name);
        }
        String flow = "unavailable";
        var storages = harness.services().lookup(PluginStorages.class);
        if (storages.isPresent()) {
            PluginStorage st = storages.get().forPlugin(FLOWS_PLUGIN);
            if (st.get(PluginStorage.GLOBAL, "flows", FLOW).isPresent()) {
                flow = "kept";
            } else {
                try {
                    var doc = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(resource("flows/" + FLOW + ".json"));
                    if (flowRoles != null && !flowRoles.isEmpty()) {
                        ArrayNode roles = doc.putArray("roles");
                        flowRoles.forEach(roles::add);
                    }
                    st.put(PluginStorage.GLOBAL, "flows", FLOW, doc);
                    flow = "installed";
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("skills", done);
        out.put("skippedSkills", kept);
        out.put("flow", flow);
        return out;
    }

    /**
     * Creates the getting-started chat of the user (a short exchange that tells what the app does and what to try)
     * unless they already have one; returns its id. Costs no model call.
     */
    public String seedChat(String userId) {
        for (ChatSessionData c : harness.sessions().list(userId)) {
            if (CHAT_TITLE.equals(c.title())) return c.chatId();
        }
        ChatSessionData chat = harness.sessions().create(CHAT_TITLE, userId);
        harness.commands().captureChatTools(chat.chatId());
        ArrayNode m = MAPPER.createArrayNode();
        m.addObject().put("role", "user").putArray("content").addObject().put("type", "text")
                .put("text", "How do I get started?");
        m.addObject().put("role", "assistant").putArray("content").addObject().put("type", "text")
                .put("text", resource("getting-started-chat.md"));
        harness.sessions().saveMessages(chat.chatId(), m);
        return chat.chatId();
    }
}
