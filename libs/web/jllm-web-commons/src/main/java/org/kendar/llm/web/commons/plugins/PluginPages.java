package org.kendar.llm.web.commons.plugins;

import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.UiEntry;
import org.kendar.llm.web.commons.ApiException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pages of the loaded plugins: the list for the navigation and the static files under
 * {@code /plugins/<id>/ui/**}. The files are public, like those of the web UI. The web UI shows a page in a sandboxed
 * frame; the {@linkplain #policy policy} of the files keeps them isolated also when one is opened by itself.
 */
public class PluginPages {

    /** The mapping of the files, and what a raw request path must look like. */
    public static final String PATH = "/plugins/{id}/ui/**";
    /** Raw path, never decoded: an escape, a parameter or a dot segment does not match a plain file name. */
    private static final Pattern FILE = Pattern.compile("/plugins/([a-z][a-z0-9-]{1,31})/ui/(.+)");
    /** An origin a policy can name; an IPv6 address or a name with other characters cannot be written there. */
    private static final Pattern ORIGIN = Pattern.compile("https?://[A-Za-z0-9.-]+(:\\d{1,5})?");
    private static final Pattern BASE_PATH = Pattern.compile("(/[A-Za-z0-9._~-]+)*");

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

    /** @param id the plugin the file belongs to */
    public record File(String id, String contentType, byte[] body) {
    }

    private final PluginCatalog catalog;
    private final String publicUrl;

    /** @param publicUrl the external base URL of this server; null when not set */
    public PluginPages(PluginCatalog catalog, String publicUrl) {
        this.catalog = catalog;
        this.publicUrl = publicUrl;
    }

    /** {@code GET /api/plugins}: the running plugins with a page; the {@code url} is relative to the web UI. */
    public List<Map<String, Object>> list() {
        return catalog.all().stream().filter(p -> catalog.running(p.id()) && p.descriptor().ui() != null).map(p -> {
            UiEntry ui = p.descriptor().ui();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("label", ui.label());
            if (ui.icon() != null) m.put("icon", ui.icon());
            m.put("url", "plugins/" + p.id() + "/ui/" + ui.entry());
            return m;
        }).toList();
    }

    /**
     * One file.
     *
     * @param rawPath the path of the request as sent, without the context path
     * @throws ApiException 404 for anything but a file of the page of a loaded plugin
     */
    public File file(String rawPath) {
        Matcher m = FILE.matcher(rawPath);
        if (!m.matches()) throw new ApiException(404, "Not found");
        try {
            byte[] body = catalog.page(m.group(1), m.group(2)).orElseThrow(() -> new ApiException(404, "Not found"));
            return new File(m.group(1), contentType(m.group(2)), body);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static String contentType(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return TYPES.getOrDefault(dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
    }

    /**
     * The {@code Content-Security-Policy} of the files of a plugin. A sandboxed page has an opaque origin, so its own
     * files are named by the address of the server instead of {@code 'self'}: scripts, styles, images and fonts of
     * this plugin only. It makes no request (its API calls go through the web UI) and only the web UI frames it.
     *
     * @param origin  scheme and host of the request, as the browser sent them
     * @param context the context path, empty or with a leading slash
     */
    public String policy(String id, String origin, String context) {
        String files = "/plugins/" + id + "/ui/";
        String own = source(origin, context, files);
        if (publicUrl != null) { // behind a proxy the browser knows the server by this address
            Matcher m = Pattern.compile("(https?://[^/]+)(.*)").matcher(publicUrl);
            String external = m.matches() ? source(m.group(1), m.group(2), files) : own;
            if (!external.equals(own)) own = own + " " + external;
        }
        return "default-src 'none'; script-src " + own + "; style-src " + own + " 'unsafe-inline'; img-src " + own
                + " data: blob:; font-src " + own + " data:; media-src " + own + " data: blob:; connect-src 'none'; "
                + "object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'; "
                + "sandbox allow-scripts allow-forms";
    }

    private static String source(String origin, String base, String files) {
        if (origin == null || !ORIGIN.matcher(origin).matches()) return "'self'";
        return origin + (BASE_PATH.matcher(base).matches() ? base + files : "");
    }
}
