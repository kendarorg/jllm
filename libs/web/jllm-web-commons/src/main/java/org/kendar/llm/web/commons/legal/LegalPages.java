package org.kendar.llm.web.commons.legal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The legal pages of an instance, read from markdown files in a folder the administrator controls
 * ({@code jllm.web.legal.dir}): {@code terms.md}, {@code acceptable-use.md}, {@code privacy.md}, {@code cookies.md}.
 * jllm ships no legal text of its own: the templates under {@code docs/legal-templates} are placeholders that
 * must be written and reviewed by the operator's legal advisers. The files are read again when they change, so an edit
 * needs no restart. The version is {@code jllm.web.legal.version} when set, else the first 12 hex digits of the SHA-256
 * of the pages; accepting means accepting that hash, so a changed text asks everybody again.
 */
public final class LegalPages {

    /** The page ids in display order, with their file and title. */
    public static final Map<String, String[]> PAGES = new LinkedHashMap<>();

    static {
        PAGES.put("terms", new String[]{"terms.md", "Terms of use"});
        PAGES.put("acceptable-use", new String[]{"acceptable-use.md", "Acceptable use"});
        PAGES.put("privacy", new String[]{"privacy.md", "Privacy notice"});
        PAGES.put("cookies", new String[]{"cookies.md", "Cookies"});
    }

    /** Largest page read. */
    public static final long MAX_BYTES = 200 * 1024;

    /** @param hash SHA-256 (hex) of the page ids and texts; the thing a user accepts */
    public record Snapshot(String version, String hash, List<Page> pages) {
    }

    public record Page(String id, String title, String markdown) {
    }

    private final boolean enabled;
    private final Path dir;
    private final String configuredVersion;
    private volatile String signature = "";
    private volatile Snapshot cached;

    /**
     * @param enabled {@code jllm.web.legal.enabled}
     * @param dir     the folder with the markdown files
     * @param version {@code jllm.web.legal.version}; blank = derived from the hash
     * @throws IllegalStateException when enabled and the folder holds none of the pages
     */
    public LegalPages(boolean enabled, Path dir, String version) {
        this.enabled = enabled;
        this.dir = dir;
        this.configuredVersion = version == null || version.isBlank() ? null : version.strip();
        if (configuredVersion != null && !configuredVersion.matches("[A-Za-z0-9._-]{1,40}")) {
            throw new IllegalArgumentException("jllm.web.legal.version must be 1-40 characters of letters, digits, '.', '_' or '-'");
        }
        if (enabled) {
            if (dir == null) throw new IllegalStateException("jllm.web.legal.dir is required when jllm.web.legal.enabled is true");
            if (snapshot().pages().isEmpty()) {
                throw new IllegalStateException("jllm.web.legal.enabled is true but " + dir
                        + " holds none of terms.md, acceptable-use.md, privacy.md, cookies.md (start from docs/legal-templates, reviewed by legal)");
            }
        }
    }

    /** Legal pages off: nothing is shown or required. */
    public static LegalPages disabled() {
        return new LegalPages(false, null, null);
    }

    public boolean enabled() {
        return enabled;
    }

    /** The current pages; empty when disabled. */
    public Snapshot snapshot() {
        if (!enabled) return new Snapshot("", "", List.of());
        String sig = signature();
        Snapshot c = cached;
        if (c != null && sig.equals(signature)) return c;
        synchronized (this) {
            if (cached != null && sig.equals(signature)) return cached;
            cached = read();
            signature = sig;
            return cached;
        }
    }

    private String signature() {
        StringBuilder sb = new StringBuilder();
        for (String[] f : PAGES.values()) {
            Path p = dir.resolve(f[0]);
            try {
                sb.append(f[0]).append(':').append(Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis())
                        .append(':').append(Files.size(p)).append(';');
            } catch (IOException e) {
                sb.append(f[0]).append(":-;");
            }
        }
        return sb.toString();
    }

    private Snapshot read() {
        List<Page> pages = new ArrayList<>();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (var e : PAGES.entrySet()) {
                Path p = dir.resolve(e.getValue()[0]);
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                if (Files.size(p) > MAX_BYTES) throw new IllegalStateException(p + " is larger than " + MAX_BYTES + " bytes");
                String text = Files.readString(p, StandardCharsets.UTF_8);
                pages.add(new Page(e.getKey(), e.getValue()[1], text));
                md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(text.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
            }
            String hash = HexFormat.of().formatHex(md.digest());
            return new Snapshot(configuredVersion != null ? configuredVersion : hash.substring(0, 12), hash, List.copyOf(pages));
        } catch (IOException e) {
            throw new IllegalStateException("The legal pages cannot be read: " + e.getMessage(), e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
