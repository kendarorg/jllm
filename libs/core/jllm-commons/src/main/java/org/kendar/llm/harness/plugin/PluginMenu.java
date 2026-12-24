package org.kendar.llm.harness.plugin;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The entries of a plugin in the main menu of the web application, and the files behind them. They run in the page of
 * the web application, with the session of the signed-in user: installing the plugin means trusting it. The files are
 * served without authentication, so they must not contain secrets.
 *
 * @param root   the resource folder in the jar, e.g. {@code /webui/}
 * @param items  at least one
 * @param style  a stylesheet in the folder, for all the items; may be null
 * @param script a module in the folder, imported once after the sign-in, with every screen closed; may be null
 */
public record PluginMenu(String root, List<MenuItem> items, String style, String script) {

    /** Never goes back: a request may bring thousands of segments. */
    private static final Pattern SEGMENTS = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*+(?:/[A-Za-z0-9_-][A-Za-z0-9._-]*+)*+");

    public PluginMenu {
        root = folder(root);
        items = items == null ? List.of() : List.copyOf(items);
        if (items.isEmpty()) throw new IllegalArgumentException("The menu of a plugin needs an item");
        Set<String> seen = new HashSet<>();
        for (MenuItem i : items) {
            if (!seen.add(i.id())) throw new IllegalArgumentException("Two menu items have the id '" + i.id() + "'");
        }
        if (style != null && !(relative(style) && style.endsWith(".css"))) {
            throw new IllegalArgumentException("Invalid stylesheet '" + style + "'");
        }
        if (script != null) script("script of the menu", script);
    }

    /** The folder without the first slash and with a last one; a folder at the top of the jar would publish its classes. */
    static String folder(String root) {
        String plain = root == null ? "" : root.replaceAll("^/+|/+$", "");
        if (!relative(plain)) throw new IllegalArgumentException("Invalid menu folder '" + plain + "'");
        return plain + "/";
    }

    /** Whether the path names a file below a folder: plain segments, no {@code ..}, no hidden file, no escape. */
    public static boolean relative(String path) {
        return path != null && SEGMENTS.matcher(path).matches();
    }

    static void script(String what, String file) {
        if (!relative(file) || !file.endsWith(".js")) throw new IllegalArgumentException("Invalid " + what + ": '" + file + "'");
    }
}
