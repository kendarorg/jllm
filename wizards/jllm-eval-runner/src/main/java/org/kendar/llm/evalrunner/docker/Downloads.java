package org.kendar.llm.evalrunner.docker;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/** Files downloaded once into a cache folder on the runner side, checked against their SHA-256. */
public final class Downloads {

    private Downloads() {
    }

    public static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 20];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                md.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code target}, downloaded from {@code url} when missing or (with {@code sha256}) when its checksum differs.
     * The download goes to {@code <target>.part} first; a download whose checksum differs is deleted and refused.
     *
     * @param sha256 the pinned checksum, null: none (the caller records the checksum of what it got)
     */
    public static Path fetch(URI url, Path target, String sha256) throws IOException {
        Files.createDirectories(target.getParent());
        if (Files.isRegularFile(target) && (sha256 == null || sha256.equals(sha256(target)))) {
            return target;
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        try {
            HttpResponse<Path> r = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofMinutes(30)).build(),
                    HttpResponse.BodyHandlers.ofFile(part));
            if (r.statusCode() != 200) {
                Files.deleteIfExists(part);
                throw new IOException("GET " + url + ": HTTP " + r.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Files.deleteIfExists(part);
            throw new IOException("interrupted", e);
        }
        if (sha256 != null && !sha256.equals(sha256(part))) {
            Files.deleteIfExists(part);
            throw new ContainerError("download of " + url + " does not match the pinned checksum " + sha256);
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }
}
