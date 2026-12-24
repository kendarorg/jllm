package org.kendar.llm.web.commons;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginServices;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * What this server needs before users can log in to other systems: an encrypted token store, and a public URL for a
 * login that sends the browser away and back.
 */
public final class LoginRequirements {

    private final boolean multiUser;
    private final boolean plainFiles;
    private final String publicUrl;

    private LoginRequirements(boolean multiUser, boolean plainFiles, String publicUrl) {
        this.multiUser = multiUser;
        this.plainFiles = plainFiles;
        this.publicUrl = publicUrl;
    }

    public static LoginRequirements of(AgentHarness harness, JllmProperties props) {
        return new LoginRequirements(harness.auth().multiUser(),
                harness.auth().tokenStore() instanceof FileTokenStore f && !f.encrypted(), publicUrl(props));
    }

    /** {@code jllm.web.public-url} without its trailing slashes; null when not set. */
    public static String publicUrl(JllmProperties props) {
        String url = props.web() == null ? null : props.web().publicUrl();
        return url == null || url.isBlank() ? null : url.strip().replaceAll("/+$", "");
    }

    /** Why a login cannot work here, {@code name} being its subject; empty when it can. */
    public Optional<String> problem(String name, boolean perUser, boolean needsRedirect) {
        if (!multiUser) return Optional.empty();
        if (perUser && plainFiles) {
            return Optional.of(name + " keeps a token per user: set JLLM_TOKEN_KEY (32 bytes, base64) to encrypt the "
                    + "token files, or tokenStore.encrypt; the users' tokens must not be readable from backups and "
                    + "volumes");
        }
        if (publicUrl == null && needsRedirect) {
            return Optional.of(name + " logs " + (perUser ? "every user" : "the administrator") + " in through a browser "
                    + "redirect: set jllm.web.public-url (the externally visible base URL of this server)");
        }
        return Optional.empty();
    }

    /**
     * Why the connections of a plugin cannot work here, whether it is loaded or not.
     *
     * @param settings its global values
     */
    public Optional<String> problem(String pluginId, PluginDescriptor descriptor, JsonNode settings) {
        // a secret variable that is not set yet does not hide the problem: the start after it is set would fail
        return PluginServices.configured(pluginId, descriptor, settings, name -> "set", w -> { }).stream()
                .map(c -> problem("Connection '" + c.connection().label() + "' of plugin '" + pluginId + "'",
                        c.connection().perUser(), c.needsRedirect()))
                .flatMap(Optional::stream).findFirst();
    }
}
