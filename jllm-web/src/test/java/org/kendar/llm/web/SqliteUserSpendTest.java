package org.kendar.llm.web;

import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlSpendingManager;

/** The shared spend checks on SQLite. */
class SqliteUserSpendTest extends AbstractUserSpendTest {

    @Override
    SpendingManager open() {
        Database db = Database.open(SqlConfig.sqliteFile(dir.resolve("spend.db")));
        closeLater(db);
        return new SqlSpendingManager(db, clock);
    }
}
