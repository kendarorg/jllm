package org.kendar.llm.audit;

import org.kendar.llm.harness.audit.AuditChain;
import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.AuditWriteException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Audit records as JSON lines, one file per day (UTC): {@code audit-YYYY-MM-DD.jsonl} in one directory. Files are only
 * appended to ({@code \n} line ends on every system), forced to disk after each batch; each line is the
 * {@link AuditChain} line of its record, so it names the hash of the line before it, across files. Retention deletes
 * whole files. A record goes to the file of its day, or to the newest file when that is later (a record stamped just
 * before midnight and written after it), so the chain always runs in file order. One process writes the directory.
 */
public final class FileAuditStore implements AuditStore {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileAuditStore.class);
    private static final Pattern NAME = Pattern.compile("audit-(\\d{4}-\\d{2}-\\d{2})\\.jsonl");

    private final Path dir;
    private final AtomicLong failures = new AtomicLong();
    private String lastHash;
    private AuditHead head;
    /** Lines in the files kept: the position of the head. */
    private long count;
    private LocalDate openDay;
    private FileChannel open;
    private boolean needsRepair;

    /** Opens (creating it when missing) the directory and finds the end of the chain. */
    public FileAuditStore(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.dir);
            repairTail();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the audit directory " + this.dir, e);
        }
    }

    /**
     * Brings the newest file back to complete lines: bytes after the last {@code \n} (a crash or a failed write cut
     * them) are copied to {@code audit-YYYY-MM-DD.jsonl.partial} for forensics and removed from the file, then the
     * chain end is recomputed from the last complete line (of the previous file when the newest becomes empty).
     * A corrupt line in the middle of a file is left alone: verify() reports it.
     */
    private void repairTail() throws IOException {
        closeChannel();
        List<DayFile> files = files();
        lastHash = null;
        head = null;
        count = 0;
        if (files.isEmpty()) {
            needsRepair = false;
            return;
        }
        DayFile last = files.get(files.size() - 1);
        openDay = last.day();
        long size = Files.size(last.path());
        if (size > 0 && !endsWithNewline(last.path(), size)) {
            byte[] bytes = Files.readAllBytes(last.path());
            int cut = bytes.length - 1;
            while (cut >= 0 && bytes[cut] != '\n') cut--;
            Path partial = last.path().resolveSibling(last.path().getFileName() + ".partial");
            Files.write(partial, java.util.Arrays.copyOfRange(bytes, cut + 1, bytes.length),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            try (FileChannel ch = FileChannel.open(last.path(), StandardOpenOption.WRITE)) {
                ch.truncate(cut + 1);
                ch.force(false);
            }
            log.warn("Audit file {} ended in a partial line ({} bytes): moved to {}", last.path(),
                    bytes.length - cut - 1, partial.getFileName());
        }
        for (DayFile f : files) {
            List<String> lines = lines(f.path());
            if (lines.isEmpty()) continue;
            count += lines.size();
            String line = lines.get(lines.size() - 1);
            lastHash = AuditChain.hash(line);
            head = headOf(line, count, lastHash);
        }
        needsRepair = false;
    }

    /** The head for the last line; with an unreadable line (verify() reports it) only the hash is known. */
    private static AuditHead headOf(String line, long seq, String hash) {
        try {
            AuditRecord r = AuditChain.parse(line).record();
            return new AuditHead(r.id(), seq, hash, r.action());
        } catch (IllegalArgumentException e) {
            return new AuditHead("?", seq, hash, null);
        }
    }

    public Path dir() {
        return dir;
    }

    @Override
    public synchronized void append(List<AuditRecord> records) {
        if (records.isEmpty()) return;
        try {
            if (needsRepair) repairTail();
            for (AuditRecord r : records) {
                LocalDate day = LocalDate.ofInstant(r.at(), ZoneOffset.UTC);
                if (openDay != null && day.isBefore(openDay)) day = openDay;
                String line = AuditChain.line(r, lastHash);
                FileChannel ch = channel(day);
                ByteBuffer buf = ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8));
                while (buf.hasRemaining()) ch.write(buf);
                lastHash = AuditChain.hash(line);
                head = new AuditHead(r.id(), ++count, lastHash, r.action());
            }
            if (open != null) open.force(false);
        } catch (IOException | RuntimeException e) { // boundary: counted, then raised as an audit write failure
            failures.addAndGet(records.size());
            closeChannel();
            needsRepair = true;
            throw new AuditWriteException("Audit write to " + dir + " failed (" + records.size() + " records): " + e, e);
        }
    }

    @Override
    public synchronized Optional<AuditHead> head() {
        if (needsRepair) {
            try {
                repairTail();
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the end of the audit chain in " + dir, e);
            }
        }
        return Optional.ofNullable(head);
    }

    private FileChannel channel(LocalDate day) throws IOException {
        if (open != null && day.equals(openDay)) return open;
        closeChannel();
        open = FileChannel.open(fileOf(day), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
        openDay = day;
        return open;
    }

    private void closeChannel() {
        if (open == null) return;
        try {
            open.close();
        } catch (IOException e) {
            log.debug("Closing audit file: {}", e.toString());
        }
        open = null;
    }

    @Override
    public List<AuditRecord> query(AuditQuery q) {
        List<DayFile> files;
        try {
            files = files();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + dir, e);
        }
        LocalDate fromDay = q.from() == null ? null : LocalDate.ofInstant(q.from(), ZoneOffset.UTC);
        LocalDate toDay = q.to() == null ? null : LocalDate.ofInstant(q.to(), ZoneOffset.UTC).plusDays(1);
        List<AuditRecord> out = new ArrayList<>();
        int skip = q.offset();
        for (int i = files.size() - 1; i >= 0 && out.size() < q.limit(); i--) {
            DayFile f = files.get(i);
            if (fromDay != null && f.day().isBefore(fromDay)) break; // older files hold older records only
            if (toDay != null && f.day().isAfter(toDay)) continue;
            List<AuditRecord> day = new ArrayList<>();
            for (String line : lines(f.path())) {
                try {
                    AuditRecord r = AuditChain.parse(line).record();
                    if (q.matches(r)) day.add(r);
                } catch (IllegalArgumentException e) {
                    // an unreadable line: verify() reports it
                }
            }
            for (int j = day.size() - 1; j >= 0 && out.size() < q.limit(); j--) {
                if (skip > 0) skip--;
                else out.add(day.get(j));
            }
        }
        return out;
    }

    @Override
    public synchronized int purgeBefore(Instant cutoff) {
        int removed = 0;
        try {
            List<DayFile> files = files();
            // the newest file is the chain anchor: it stays even when its whole day is older than the cutoff
            for (DayFile f : files.subList(0, Math.max(0, files.size() - 1))) {
                Instant end = f.day().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                if (end.isAfter(cutoff)) break;
                if (f.day().equals(openDay)) closeChannel();
                removed += lines(f.path()).size();
                Files.delete(f.path());
                log.info("Audit retention: deleted {}", f.path().getFileName());
            }
        } catch (IOException e) {
            log.warn("Audit retention in {} failed: {}", dir, e.toString());
        }
        count -= removed; // positions shift: the head keeps its record and hash
        if (head != null) head = new AuditHead(head.id(), count, head.hash(), head.action());
        return removed;
    }

    @Override
    public AuditVerification verify() {
        List<DayFile> files;
        try {
            files = files();
        } catch (IOException e) {
            return AuditVerification.broken(0, dir.toString(), "Cannot list: " + e.getMessage(), null);
        }
        // the anchors by the record they name (matched by id and hash: positions shift with retention)
        Map<String, List<AuditHead>> anchors = new HashMap<>();
        for (DayFile f : files) {
            for (String line : lines(f.path())) {
                try {
                    AuditHead h = AuditHead.ofAnchor(AuditChain.parse(line).record());
                    if (h != null) anchors.computeIfAbsent(h.id(), k -> new ArrayList<>()).add(h);
                } catch (IllegalArgumentException e) {
                    // the walk below reports it
                }
            }
        }
        AuditHead confirmed = null;
        long checked = 0;
        String prevHash = null;
        boolean first = true;
        for (DayFile f : files) {
            List<String> lines = lines(f.path());
            for (int i = 0; i < lines.size(); i++) {
                String where = f.path().getFileName() + ":" + (i + 1);
                AuditChain.Link link;
                try {
                    link = AuditChain.parse(lines.get(i));
                } catch (IllegalArgumentException e) {
                    return AuditVerification.broken(checked, where, "Unreadable line", confirmed);
                }
                if (!first && !java.util.Objects.equals(prevHash, link.prev())) {
                    return AuditVerification.broken(checked, where + " (" + link.record().id() + ")",
                            "The line does not carry the hash of the line before it: a line was changed, removed or "
                                    + "inserted", confirmed);
                }
                first = false;
                prevHash = AuditChain.hash(lines.get(i));
                for (AuditHead a : anchors.getOrDefault(link.record().id(), List.of())) {
                    if (!a.hash().equals(prevHash)) {
                        return AuditVerification.broken(checked, where + " (" + link.record().id() + ")",
                                "The line does not match the hash an anchor recorded for it: the chain was rewritten "
                                        + "at or before this line", confirmed);
                    }
                    confirmed = a; // anchors name older lines as the chain goes on: the last one met is the newest
                }
                checked++;
            }
        }
        return AuditVerification.valid(checked, confirmed);
    }

    @Override
    public long failures() {
        return failures.get();
    }

    @Override
    public synchronized void close() {
        closeChannel();
    }

    private record DayFile(LocalDate day, Path path) {
    }

    /** The day files, oldest first. */
    private List<DayFile> files() throws IOException {
        List<DayFile> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                Matcher m = NAME.matcher(p.getFileName().toString());
                if (!m.matches() || !Files.isRegularFile(p)) continue;
                try {
                    out.add(new DayFile(LocalDate.parse(m.group(1)), p));
                } catch (DateTimeParseException e) {
                    // not ours
                }
            }
        }
        out.sort(java.util.Comparator.comparing(DayFile::day));
        return out;
    }

    private Path fileOf(LocalDate day) {
        return dir.resolve("audit-" + day + ".jsonl");
    }

    /** The non-empty lines of a file; a file gone meanwhile (retention) has none. */
    private static List<String> lines(Path p) {
        List<String> out = new ArrayList<>();
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.isEmpty()) out.add(line);
            }
        } catch (java.nio.file.NoSuchFileException e) {
            return List.of();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + p, e);
        }
        return out;
    }

    private static boolean endsWithNewline(Path p, long size) throws IOException {
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
            ByteBuffer b = ByteBuffer.allocate(1);
            ch.read(b, size - 1);
            return b.get(0) == '\n';
        }
    }
}
