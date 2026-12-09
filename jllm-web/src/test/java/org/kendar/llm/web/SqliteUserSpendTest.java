package org.kendar.llm.web;

import org.kendar.llm.harness.identity.UserSpendRepository;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlStores;

/** The shared spend checks on SQLite. */
class SqliteUserSpendTest extends AbstractUserSpendTest {

    @Override
    UserSpendRepository open() {
        SqlStores stores = SqlStores.open(SqlConfig.sqliteFile(dir.resolve("spend.db")), null);
        closeLater(stores);
        return stores.userSpend();
    }
}
