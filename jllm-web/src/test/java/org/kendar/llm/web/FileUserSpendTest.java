package org.kendar.llm.web;

import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.web.users.FileSpendingManager;

/** The shared spend checks on the file store. */
class FileUserSpendTest extends AbstractUserSpendTest {

    @Override
    SpendingManager open() {
        return new FileSpendingManager(dir.resolve("spend"), WebauthFixture.MAPPER, clock);
    }
}
