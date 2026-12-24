package org.kendar.llm.harness.sandbox;

import org.kendar.llm.snapshot.LocalSnapshotStore;
import org.kendar.llm.snapshot.Snapshot;
import org.kendar.llm.snapshot.SnapshotFile;
import org.kendar.llm.snapshot.SnapshotKeys;
import org.kendar.llm.snapshot.Snapshots;
import org.kendar.llm.snapshot.WorkspaceSnapshotStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/** A local snapshot store that records the calls and can be made to fail the saves of some owners. */
final class RecordingSnapshotStore implements WorkspaceSnapshotStore {

    final LocalSnapshotStore real;
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile Predicate<String> failSave = o -> false;

    RecordingSnapshotStore(Path dir) {
        real = new LocalSnapshotStore(dir, SnapshotKeys.of(SnapshotKeys.generate(), List.of()));
    }

    Snapshots snapshots() {
        return new Snapshots(this, null, null);
    }

    @Override
    public String backend() {
        return real.backend();
    }

    @Override
    public Snapshot save(String owner, InputStream zip) throws IOException {
        calls.add("save " + owner);
        if (failSave.test(owner)) throw new IOException("storage is down");
        return real.save(owner, zip);
    }

    @Override
    public SnapshotFile restore(String owner, String id) throws IOException {
        calls.add("restore " + owner);
        return real.restore(owner, id);
    }

    @Override
    public List<Snapshot> list(String owner) throws IOException {
        return real.list(owner);
    }

    @Override
    public Set<String> owners() throws IOException {
        return real.owners();
    }

    @Override
    public boolean delete(String owner, String id) throws IOException {
        calls.add("delete " + owner);
        return real.delete(owner, id);
    }

    @Override
    public int deleteOwner(String owner) throws IOException {
        calls.add("deleteOwner " + owner);
        return real.deleteOwner(owner);
    }

    @Override
    public void ping() throws IOException {
        real.ping();
    }
}
