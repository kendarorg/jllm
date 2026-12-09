package org.kendar.llm.web;

import org.kendar.llm.harness.identity.UserSpendRepository;
import org.kendar.llm.web.users.FileUserSpendRepository;

/** The shared spend checks on the file store. */
class FileUserSpendTest extends AbstractUserSpendTest {

    @Override
    UserSpendRepository open() {
        return new FileUserSpendRepository(dir.resolve("spend"), WebauthFixture.MAPPER);
    }
}
