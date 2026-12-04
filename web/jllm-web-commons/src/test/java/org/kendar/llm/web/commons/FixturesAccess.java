package org.kendar.llm.web.commons;

import org.kendar.llm.harness.AgentHarness;

import java.nio.file.Path;

/** Lets tests of other packages of this module use the package-private {@link Fixtures}. */
public final class FixturesAccess {
    private FixturesAccess() {
    }

    public static AgentHarness harness(Path dir) {
        return Fixtures.harness(dir);
    }
}
