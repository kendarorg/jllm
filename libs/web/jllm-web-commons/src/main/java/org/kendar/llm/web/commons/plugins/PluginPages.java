package org.kendar.llm.web.commons.plugins;

import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.web.commons.ApiException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The menu items of the running plugins: the list for the web UI and the static files behind them, under
 * {@code /plugins/<id>/ui/**}. The files are public, like those of the web UI, which loads the component of an item into
 * its own page.
 */
public class PluginPages {

    /** The mapping of the files, and what a raw request path must look like. */
    public static final String PATH = "/plugins/{id}/ui/**";
    /** Raw path, never decoded: an escape, a parameter or a dot segment does not match a plain file name. */
    private static final Pattern FILE = Pattern.compile("/plugins/([a-z][a-z0-9-]{1,31})/ui/(.+)");

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html;charset=UTF-8"), Map.entry("htm", "text/html;charset=UTF-8"),
            Map.entry("js", "text/javascript;charset=UTF-8"), Map.entry("mjs", "text/javascript;charset=UTF-8"),
            Map.entry("css", "text/css;charset=UTF-8"), Map.entry("json", "application/json;charset=UTF-8"),
            Map.entry("map", "application/json;charset=UTF-8"), Map.entry("txt", "text/plain;charset=UTF-8"),
            Map.entry("md", "text/plain;charset=UTF-8"), Map.entry("svg", "image/svg+xml;charset=UTF-8"),
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("avif", "image/avif"),
            Map.entry("ico", "image/x-icon"), Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"),
            Map.entry("ttf", "font/ttf"), Map.entry("otf", "font/otf"), Map.entry("wasm", "application/wasm"),
            Map.entry("mp3", "audio/mpeg"), Map.entry("mp4", "video/mp4"), Map.entry("webm", "video/webm"));

    public record File(String contentType, byte[] body) {
    }

    private final PluginCatalog catalog;

    public PluginPages(PluginCatalog catalog) {
        this.catalog = catalog;
    }

    /**
     * {@code GET /api/plugins}: the running plugins with a menu ({@code id}, {@code items}, {@code style},
     * {@code script}). The addresses are relative to the web UI.
     */
    public List<Map<String, Object>> list() {
        return catalog.all().stream().filter(p -> p.descriptor().menu() != null && catalog.running(p.id())).map(p -> {
            String files = "plugins/" + p.id() + "/ui/";
            PluginMenu menu = p.descriptor().menu();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("items", menu.items().stream().map(i -> item(i, files)).toList());
            if (menu.style() != null) m.put("style", files + menu.style());
            if (menu.script() != null) m.put("script", files + menu.script());
            return m;
        }).toList();
    }

    private static Map<String, Object> item(MenuItem i, String files) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", i.id());
        m.put("label", i.label());
        if (i.icon() != null) m.put("icon", i.icon());
        m.put("order", i.order());
        m.put("url", files + i.component());
        return m;
    }

    /**
     * One file.
     *
     * @param rawPath the path of the request as sent, without the context path
     * @throws ApiException 404 for anything but a file of the menu of a running plugin
     */
    public File file(String rawPath) {
        Matcher m = FILE.matcher(rawPath);
        if (!m.matches()) throw new ApiException(404, "Not found");
        try {
            byte[] body = catalog.file(m.group(1), m.group(2)).orElseThrow(() -> new ApiException(404, "Not found"));
            return new File(contentType(m.group(2)), body);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static String contentType(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return TYPES.getOrDefault(dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
    }
}
