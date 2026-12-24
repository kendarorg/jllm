package org.kendar.llm.harness.plugin;

import java.util.regex.Pattern;

/**
 * The page of a plugin: static files in its jar, shown by the web application in a sandboxed frame. The files are served
 * without authentication, so they must not contain secrets.
 *
 * @param label the navigation entry
 * @param icon  one or two characters (an emoji) shown with the label; may be null
 * @param root  the resource folder in the jar, e.g. {@code /webui/}
 * @param entry the file to open, relative to the root, e.g. {@code index.html}
 */
public record UiEntry(String label, String icon, String root, String entry) {

    private static final Pattern SEGMENTS = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*");

    public UiEntry {
        if (label == null || label.isBlank()) throw new IllegalArgumentException("The page of a plugin needs a label");
        root = root == null ? "" : root.replaceAll("^/+|/+$", "");
        // a page at the top of the jar would publish its classes
        if (!SEGMENTS.matcher(root).matches()) throw new IllegalArgumentException("Invalid page folder '" + root + "'");
        if (!relative(entry)) throw new IllegalArgumentException("Invalid page '" + entry + "'");
        root = root + "/";
    }

    /** Whether the path names a file below a folder: plain segments, no {@code ..}, no hidden file, no escape. */
    public static boolean relative(String path) {
        return path != null && SEGMENTS.matcher(path).matches();
    }
}
