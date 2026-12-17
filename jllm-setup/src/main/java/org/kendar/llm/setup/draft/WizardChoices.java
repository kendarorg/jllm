package org.kendar.llm.setup.draft;

/**
 * What the wizard decided that is not a jllm settings section: where apply writes, the interface, the security level,
 * the auth mode (a startup property, so it goes into the run command) and the plugin directory. Kept in
 * {@code choices.json} next to the settings sections, never written into them.
 *
 * @param ui         {@code web} or {@code cli}
 * @param store      where apply writes at the end
 * @param level      {@code quick}, {@code standard} or {@code hardened}
 * @param authMode   {@code password}, {@code oidc} or {@code both} (web only)
 * @param oidc       issuer, client id and public URL, needed when the auth mode uses OIDC
 * @param pluginDir  the folder the plugin list is read from; blank = none
 */
public record WizardChoices(String ui, Store store, String level, String authMode, Oidc oidc, String pluginDir) {

    /** @param kind {@code directory} (a {@code .jllm} folder) or {@code sql}; the SQL connection is never stored */
    public record Store(String kind, String directory) {
    }

    public record Oidc(String issuer, String clientId, String publicUrl) {
    }
}
