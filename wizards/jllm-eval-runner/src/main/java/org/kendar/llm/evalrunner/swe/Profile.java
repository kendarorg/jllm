package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.docker.Downloads;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The fixed benchmark profile: the settings file every run uses ({@code eval/jllm-swe/settings.json}) and the hashes recorded with a run. */
public final class Profile {

    public static final String SYSTEM_PROMPT_RESOURCE = "agent-harness/prompts/system-prompt.md";
    /** Tools a benchmark run must not offer: the network, other servers, sub-agents. */
    public static final List<String> REQUIRED_DENY = List.of("web_fetch", "web_download", "web_search", "wikipedia_search", "task", "mcp__.*");
    /** Sections that would bring the user's own configuration into the run. */
    public static final List<String> EMPTY_SECTIONS = List.of("mcpServers", "restApis", "skills", "agents", "providers", "plugins");

    private Profile() {
    }

    public static Path settingsFile(Path repo) {
        return repo.resolve("eval").resolve("jllm-swe").resolve("settings.json");
    }

    /** SHA-256 of the default system prompt packed in the jar (plus the {@code --system-prompt-file} text, when given). */
    public static String systemPromptSha256(Path jar, Path extraFile) throws IOException {
        try (ZipFile z = new ZipFile(jar.toFile())) {
            ZipEntry e = z.getEntry(SYSTEM_PROMPT_RESOURCE);
            if (e == null) {
                return "unknown (no " + SYSTEM_PROMPT_RESOURCE + " in the jar)";
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = z.getInputStream(e)) {
                md.update(in.readAllBytes());
            }
            if (extraFile != null) {
                md.update(Files.readAllBytes(extraFile));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(Path file) throws IOException {
        return Downloads.sha256(file);
    }

    private static boolean truthy(JsonNode v) {
        return v != null && !v.isNull() && !v.isMissingNode() && !(v.isContainerNode() && v.isEmpty())
                && !(v.isTextual() && v.textValue().isEmpty()) && !(v.isBoolean() && !v.booleanValue())
                && !(v.isNumber() && v.asDouble() == 0);
    }

    /** What is wrong with a benchmark settings document; empty when it is a valid profile. */
    public static List<String> settingsProblems(JsonNode settings) {
        List<String> out = new ArrayList<>();
        List<String> deny = new ArrayList<>();
        settings.path("permissions").path("deny").forEach(x -> deny.add(x.asText()));
        for (String rule : REQUIRED_DENY) {
            if (!deny.contains(rule)) {
                out.add("permissions.deny lacks '" + rule + "'");
            }
        }
        for (String name : EMPTY_SECTIONS) {
            if (truthy(settings.get(name))) {
                out.add("'" + name + "' must be empty in the benchmark profile");
            }
        }
        for (JsonNode p : settings.path("providers")) {
            if (p.isObject() && truthy(p.get("fast"))) {
                out.add("a fast provider is set (auto mode would run the classifier)");
            }
        }
        if (truthy(settings.get("defaultProvider"))) {
            out.add("defaultProvider must not be set: the provider comes from the command line");
        }
        return out;
    }
}
