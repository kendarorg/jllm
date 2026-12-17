package org.kendar.llm.setup.draft;

/**
 * What the wizard decided that is not a jllm settings section: where apply writes, the interface, the security level,
 * the auth mode (a startup property, so it goes into the run command), the plugin directory and the jars the run
 * command starts. Kept in {@code setup.json} next to the setup jar ({@link SetupFile}), never written into the settings.
 *
 * @param ui         {@code web} or {@code cli}
 * @param store      where apply writes at the end
 * @param level      {@code quick}, {@code standard} or {@code hardened}
 * @param authMode   {@code password}, {@code oidc} or {@code both} (web only)
 * @param oidc       issuer, client id and public URL, needed when the auth mode uses OIDC
 * @param pluginDir  the folder the plugin list is read from; blank = none
 * @param webJar     the jllm-web jar the run command starts; null = not chosen yet
 * @param cliJar     the jllm-cli jar the run command starts; null = not chosen yet
 */
public record WizardChoices(String ui, Store store, String level, String authMode, Oidc oidc, String pluginDir,
                            String webJar, String cliJar) {

    public static final WizardChoices NONE = new WizardChoices(null, null, null, null, null, null, null, null);

    /**
     * @param kind      {@code directory} (a {@code .jllm} folder) or {@code sql}
     * @param directory the folder, for {@code directory}
     * @param jdbcUrl   the JDBC URL of the last SQL apply, without any password parameter; user and password are never
     *                  stored
     */
    public record Store(String kind, String directory, String jdbcUrl) {
    }

    public record Oidc(String issuer, String clientId, String publicUrl) {
    }

    public WizardChoices withStart(String ui, Store store, String level, String authMode, Oidc oidc) {
        return new WizardChoices(ui, store, level, authMode, oidc, pluginDir, webJar, cliJar);
    }

    public WizardChoices withPluginDir(String pluginDir) {
        return new WizardChoices(ui, store, level, authMode, oidc, pluginDir, webJar, cliJar);
    }

    public WizardChoices withJars(String webJar, String cliJar) {
        return new WizardChoices(ui, store, level, authMode, oidc, pluginDir, webJar, cliJar);
    }

    public WizardChoices withStore(Store store) {
        return new WizardChoices(ui, store, level, authMode, oidc, pluginDir, webJar, cliJar);
    }
}
