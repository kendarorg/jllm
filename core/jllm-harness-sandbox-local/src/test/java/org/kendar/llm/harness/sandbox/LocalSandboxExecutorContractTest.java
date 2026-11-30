package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.testing.SandboxExecutorContract;

import java.nio.file.Path;

/** The shared executor contract, for the local process executor. */
class LocalSandboxExecutorContractTest extends SandboxExecutorContract {

    @Override
    protected SandboxExecutor newExecutor(Path base) {
        return LocalSandboxExecutor.of(HarnessConfig.defaults().withLocalDirSandboxAllowed(false)
                .withSandboxBaseDir(base.toString()).withSandboxTimeoutSeconds(10));
    }
}
