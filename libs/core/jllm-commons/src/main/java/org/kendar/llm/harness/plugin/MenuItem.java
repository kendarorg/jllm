package org.kendar.llm.harness.plugin;

import java.util.regex.Pattern;

/**
 * An entry a plugin adds to the main menu of the web application. It opens a Vue component of the plugin in the main
 * view, which gets the props {@code me} (the signed-in user) and {@code param} (what it was opened with, or null).
 *
 * @param id        unique in the plugin; {@code <plugin>/<id>} names the item in the scripts
 * @param label     the text of the entry
 * @param icon      one or two characters (an emoji) shown with the label; may be null
 * @param order     the items of all the plugins are sorted by it, the lowest first
 * @param component the module in the {@linkplain PluginMenu#root() folder} whose default export is the component
 */
public record MenuItem(String id, String label, String icon, int order, String component) {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    public MenuItem {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid menu item id '" + id + "'");
        if (label == null || label.isBlank()) throw new IllegalArgumentException("The menu item '" + id + "' needs a label");
        PluginMenu.script("component of the menu item '" + id + "'", component);
    }
}
