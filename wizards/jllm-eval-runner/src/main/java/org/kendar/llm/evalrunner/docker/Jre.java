package org.kendar.llm.evalrunner.docker;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * The pinned Temurin JRE for Linux x64 that runs jllm-cli inside the containers: downloaded once into the cache folder
 * (checked against its SHA-256), copied into the container as the {@code .tar.gz} and extracted there.
 *
 * @param archive the downloaded {@code .tar.gz}
 * @param sha256  its checksum (recorded with a run)
 */
public record Jre(Path archive, String sha256, String version) {

    public static final String VERSION = "21.0.13.1+2";
    public static final URI URL = URI.create("https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/"
            + "OpenJDK21U-jre_x64_linux_hotspot_21.0.13.1_2.tar.gz");
    /** From the Adoptium API. */
    public static final String SHA256 = "18f44fab9065217f3ba61d0eef8a7b5f3c3713aa7293001b0d4ac10ede3850f0";

    /** The JRE in {@code cacheDir}, downloaded when missing or damaged. */
    public static Jre ensure(Path cacheDir) throws IOException {
        return ensure(cacheDir, URL, SHA256);
    }

    static Jre ensure(Path cacheDir, URI url, String sha256) throws IOException {
        String path = url.getPath();
        Path gz = Downloads.fetch(url, cacheDir.resolve(path.substring(path.lastIndexOf('/') + 1)), sha256);
        return new Jre(gz, sha256, VERSION);
    }

    /** Adds the archive to a tar for {@code /} as {@code <dir>/jre.tar.gz} ({@code dir} without the leading slash). */
    public Tar addTo(Tar tar, String dir) {
        return tar.file(dir + "/jre.tar.gz", archive);
    }

    /** Extracts the archive added by {@link #addTo} into {@code /<dir>/jre} (top folder dropped) and deletes it. */
    public void install(Container c, String dir) {
        String gz = "/" + dir + "/jre.tar.gz";
        String jre = "/" + dir + "/jre";
        Exec r = c.sh("mkdir -p " + jre + " && tar -xzf " + gz + " -C " + jre + " --strip-components=1 && rm -f " + gz,
                Duration.ofMinutes(10));
        if (r.rc() == null || r.rc() != 0) {
            throw new ContainerError("cannot extract the JRE (" + r.rc() + "): " + r.err().strip());
        }
    }
}
