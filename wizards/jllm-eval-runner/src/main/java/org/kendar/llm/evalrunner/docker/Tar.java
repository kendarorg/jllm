package org.kendar.llm.evalrunner.docker;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * A tar for {@code docker cp - NAME:/}: relative member names ({@code jllm/out}), directories first, file contents from
 * memory or streamed from a file.
 */
public final class Tar {

    private record Member(String name, boolean dir, byte[] data, Path file, int mode) {
    }

    private final List<Member> members = new ArrayList<>();
    private byte[] raw;

    /** A tar made elsewhere (ownership, modes and times of its own), written as it is. */
    public static Tar raw(byte[] tar) {
        Tar t = new Tar();
        t.raw = tar;
        return t;
    }

    public Tar dir(String name) {
        members.add(new Member(name, true, null, null, 0755));
        return this;
    }

    public Tar file(String name, byte[] data) {
        return file(name, data, false);
    }

    public Tar file(String name, byte[] data, boolean executable) {
        members.add(new Member(name, false, data, null, executable ? 0755 : 0644));
        return this;
    }

    /** A file copied from the host when the tar is written. */
    public Tar file(String name, Path from) {
        members.add(new Member(name, false, null, from, 0644));
        return this;
    }

    public void writeTo(OutputStream out) throws IOException {
        if (raw != null) {
            out.write(raw);
            out.flush();
            return;
        }
        // whole seconds: a fractional time needs a PAX header first, and docker build then no longer sees a tar on stdin
        Date now = new Date(System.currentTimeMillis() / 1000 * 1000);
        TarArchiveOutputStream tar = new TarArchiveOutputStream(out);
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
        for (Member m : members.stream().filter(Member::dir).toList()) {
            TarArchiveEntry e = new TarArchiveEntry(m.name() + "/", TarArchiveEntry.LF_DIR);
            e.setMode(TarArchiveEntry.DEFAULT_DIR_MODE & ~0777 | m.mode());
            e.setModTime(now);
            tar.putArchiveEntry(e);
            tar.closeArchiveEntry();
        }
        for (Member m : members.stream().filter(x -> !x.dir()).toList()) {
            TarArchiveEntry e = new TarArchiveEntry(m.name());
            e.setMode(TarArchiveEntry.DEFAULT_FILE_MODE & ~0777 | m.mode());
            e.setModTime(now);
            e.setSize(m.data() != null ? m.data().length : Files.size(m.file()));
            tar.putArchiveEntry(e);
            if (m.data() != null) {
                tar.write(m.data());
            } else {
                try (InputStream in = Files.newInputStream(m.file())) {
                    in.transferTo(tar);
                }
            }
            tar.closeArchiveEntry();
        }
        tar.finish();
        tar.flush();
    }

    public byte[] bytes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeTo(out);
        return out.toByteArray();
    }

    /**
     * Writes the first regular file of a tar stream to {@code target}, without holding it in memory; false when the
     * stream has none.
     */
    public static boolean firstFileTo(InputStream in, Path target) throws IOException {
        TarArchiveInputStream tar = new TarArchiveInputStream(in);
        TarArchiveEntry e;
        while ((e = tar.getNextEntry()) != null) {
            if (e.isFile()) {
                try (OutputStream out = Files.newOutputStream(target)) {
                    tar.transferTo(out);
                }
                return true;
            }
        }
        return false;
    }

    /** The content of the first regular file of a tar stream ({@code docker cp NAME:PATH -}); empty when it has none. */
    public static byte[] firstFile(InputStream in) throws IOException {
        TarArchiveInputStream tar = new TarArchiveInputStream(in);
        TarArchiveEntry e;
        while ((e = tar.getNextEntry()) != null) {
            if (e.isFile()) {
                return tar.readAllBytes();
            }
        }
        return new byte[0];
    }
}
