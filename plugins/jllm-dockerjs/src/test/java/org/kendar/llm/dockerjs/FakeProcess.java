package org.kendar.llm.dockerjs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;

/** A process whose stdout the test writes and whose stdin it reads. */
final class FakeProcess extends Process {

    final PipedOutputStream stdoutWriter = new PipedOutputStream();
    final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
    private final PipedInputStream stdout;
    volatile boolean destroyed;

    FakeProcess() throws IOException {
        this.stdout = new PipedInputStream(stdoutWriter, 1 << 16);
    }

    @Override
    public OutputStream getOutputStream() {
        return stdin;
    }

    @Override
    public InputStream getInputStream() {
        return stdout;
    }

    @Override
    public InputStream getErrorStream() {
        return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
        return 0;
    }

    @Override
    public int exitValue() {
        return 0;
    }

    @Override
    public void destroy() {
        destroyed = true;
        try {
            stdoutWriter.close();
        } catch (IOException e) {
            // already closed
        }
    }

    @Override
    public boolean isAlive() {
        return !destroyed;
    }
}
