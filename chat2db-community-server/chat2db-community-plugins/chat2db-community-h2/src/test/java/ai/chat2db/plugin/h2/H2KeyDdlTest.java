package ai.chat2db.plugin.h2;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class H2KeyDdlTest {

    @Test
    void exportedDdlEnforcesPrimaryKeysAndUniqueIndexes() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            create.execute("CREATE TABLE rates (id INT PRIMARY KEY, region VARCHAR(9) NOT NULL)");
            create.execute("CREATE UNIQUE INDEX unq ON rates(region DESC)");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            replay.execute("INSERT INTO rates VALUES(1, 'A')");
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(1, 'B')")).getSQLState());
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(2, 'A')")).getSQLState());
            assertEquals(keys(source), keys(target));
            assertEquals(indexes(source), indexes(target));
        }
    }

    @Test
    void keepsCompositeOrderAndExplicitIndexesEvenOnThePrimaryKeyColumns() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            create.execute("""
                CREATE TABLE rates (a INT, b INT, c INT, "d""e" INT,
                    CONSTRAINT "p""k" PRIMARY KEY(b DESC, a), CONSTRAINT u UNIQUE("d""e", c))
                """);
            create.execute("CREATE UNIQUE INDEX same ON rates(b DESC, a)");
            create.execute("CREATE INDEX \"i\"\"x\" ON rates(c, \"d\"\"e\" DESC)");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            assertEquals(keys(source), keys(target));
            assertEquals(indexes(source), indexes(target));
        }
    }

    @Test
    void preservesSharedIndexesAndDoesNotMakeIncludedColumnsPartOfTheUniqueKey() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            create.execute("CREATE TABLE rates (a INT, b INT, c INT, d INT, CONSTRAINT z PRIMARY KEY(b DESC, a))");
            create.execute("ALTER TABLE rates ADD CONSTRAINT also UNIQUE(a, b)");
            create.execute("ALTER TABLE rates ADD CONSTRAINT z2 UNIQUE(c DESC, a)");
            create.execute("ALTER TABLE rates ADD CONSTRAINT a2 UNIQUE(a, c)");
            create.execute("CREATE UNIQUE INDEX custom ON rates(c DESC, d)");
            create.execute("ALTER TABLE rates ADD CONSTRAINT reused UNIQUE(d, c)");
            create.execute("CREATE UNIQUE INDEX a_primary ON rates(a, b)");
            create.execute("CREATE UNIQUE INDEX a_custom ON rates(c, d)");
            create.execute("CREATE UNIQUE INDEX covering ON rates(b) INCLUDE(c)");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            assertEquals(keys(source), keys(target));
            assertEquals(indexes(source), indexes(target));
            replay.execute("DROP INDEX a_primary");
            replay.execute("DROP INDEX a_custom");
            replay.execute("INSERT INTO rates VALUES(1, 2, 3, 4)");
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(5, 2, 6, 7)")).getSQLState());
        }
    }

    @Test
    void readsLegacyConstraintsWithoutIndexNamesOnTableConstraints() throws SQLException {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:;OLD_INFORMATION_SCHEMA=TRUE");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            create.execute("CREATE TABLE rates (id INT PRIMARY KEY, a INT, b INT, CONSTRAINT u UNIQUE(b, a))");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            replay.execute("INSERT INTO rates VALUES(1, 2, 3)");
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(1, 3, 2)")).getSQLState());
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(2, 2, 3)")).getSQLState());
        }
    }

    @Test
    void preservesNullsNotDistinctForConstraintsAndStandaloneIndexes() throws SQLException {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            try (var columns = source.getMetaData().getColumns(null, "INFORMATION_SCHEMA", "INDEXES", "NULLS_DISTINCT")) {
                org.junit.jupiter.api.Assumptions.assumeTrue(columns.next(), "Requires H2 NULLS_DISTINCT metadata");
            }
            create.execute("CREATE TABLE rates (a INT UNIQUE NULLS NOT DISTINCT, b INT, c INT)");
            create.execute("CREATE UNIQUE NULLS ALL DISTINCT INDEX u ON rates(b, c)");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            replay.execute("INSERT INTO rates VALUES(NULL, 1, 2), (1, NULL, 2)");
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(NULL, 3, 4)")).getSQLState());
            assertEquals("23505", assertThrows(SQLException.class,
                () -> replay.execute("INSERT INTO rates VALUES(2, NULL, 2)")).getSQLState());
            replay.execute("INSERT INTO rates VALUES(3, NULL, NULL), (4, NULL, NULL)");
        }
    }

    @Test
    void userIndexesCanOccupyThePreferredNamesOfConstraintIndexes() throws SQLException {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:");
             Statement create = source.createStatement();
             Statement replay = target.createStatement()) {
            create.execute("CREATE TABLE rates (a INT NOT NULL, b INT, c INT)");
            create.execute("CREATE INDEX primary_key_4 ON rates(c)");
            create.execute("CREATE INDEX x_index_4 ON rates(b)");
            create.execute("ALTER TABLE rates ADD CONSTRAINT x UNIQUE(a)");
            create.execute("ALTER TABLE rates ADD CONSTRAINT pk PRIMARY KEY(a)");
            create.execute("CREATE UNIQUE INDEX same ON rates(a)");
            replay.execute(new H2Meta().tableDDL(source, source.getCatalog(), "PUBLIC", "RATES"));
            assertEquals(keys(source), keys(target));
            assertEquals(indexes(source), indexes(target));
        }
    }

    private static List<String> keys(Connection connection) throws SQLException {
        return read(connection, """
            SELECT c.CONSTRAINT_NAME, c.CONSTRAINT_TYPE, c.INDEX_NAME, k.COLUMN_NAME
            FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS c
            JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE k USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
            WHERE c.TABLE_NAME = 'RATES' ORDER BY c.CONSTRAINT_NAME, k.ORDINAL_POSITION
            """);
    }

    private static List<String> indexes(Connection connection) throws SQLException {
        return read(connection, """
            SELECT i.INDEX_NAME, i.IS_GENERATED, c.IS_UNIQUE, c.COLUMN_NAME, c.ORDERING_SPECIFICATION
            FROM INFORMATION_SCHEMA.INDEX_COLUMNS c
            JOIN INFORMATION_SCHEMA.INDEXES i ON i.INDEX_SCHEMA = c.INDEX_SCHEMA AND i.INDEX_NAME = c.INDEX_NAME
            WHERE c.TABLE_NAME = 'RATES' ORDER BY i.INDEX_NAME, c.ORDINAL_POSITION
            """);
    }

    private static List<String> read(Connection connection, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement query = connection.createStatement(); var result = query.executeQuery(sql)) {
            while (result.next()) {
                for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                    rows.add(result.getString(i));
                }
            }
        }
        return rows;
    }
}
