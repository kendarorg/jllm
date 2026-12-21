package org.kendar.llm.harness.sandbox;

import java.util.regex.Pattern;

/**
 * The container image {@code run_js} scripts of the container strategy run in, published in the host's service registry
 * by a host that lets an administrator set it (the web UI). Read at each use, so a change applies to the next script.
 */
@FunctionalInterface
public interface ScriptImage {

    /** A reference: {@code repo/name:tag} or {@code repo/name@sha256:...} (what docker accepts, without shell tricks). */
    Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:-]{0,254}(@sha256:[0-9a-f]{64})?");

    /** @return the image; null or blank when none is set (the scripts run in the chat's sandbox container) */
    String image();

    /** Whether {@code image} is a valid image reference. */
    static boolean valid(String image) {
        return image != null && REFERENCE.matcher(image).matches();
    }
}
