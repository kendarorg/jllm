package org.kendar.llm.harness.auth;

/**
 * The shared credential of a provider (shared OAuth login or service token) cannot be used: its refresh or fetch
 * failed. Handled like {@link LoginRequiredException} by the callers, but the message tells the user to connect their
 * own account or to contact the administrator. It never leads to the global key. The message never contains a token.
 */
public class SharedCredentialUnavailableException extends LoginRequiredException {

    /** @param source "provider:&lt;name&gt;" */
    public SharedCredentialUnavailableException(String source, Throwable cause) {
        super(source, "Shared account for " + name(source)
                + " is unavailable: connect your own account or contact the administrator", cause);
    }

    /** The caller is not on the allow-list of the shared credential. */
    public static SharedCredentialUnavailableException notAllowed(String source) {
        return new SharedCredentialUnavailableException(source, "Shared account for " + name(source)
                + " is not available to you: connect your own account or ask the administrator for access");
    }

    private SharedCredentialUnavailableException(String source, String message) {
        super(source, message, null);
    }

    private static String name(String source) {
        return source != null && source.startsWith("provider:") ? source.substring("provider:".length()) : source;
    }
}
