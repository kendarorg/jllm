package org.kendar.llm.harness.sandbox.testing;

import org.kendar.llm.harness.sandbox.DirLayout;
import org.kendar.llm.harness.sandbox.Layout;

import java.nio.file.Path;

/** Layouts over a test's temporary directory. */
public final class TempLayouts {

    private TempLayouts() {
    }

    /** The default layout: one directory per chat under {@code base}. */
    public static Layout perChat(Path base) {
        return new DirLayout(base.toAbsolutePath().normalize());
    }
}
